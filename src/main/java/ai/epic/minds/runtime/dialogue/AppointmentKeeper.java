package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.AppointmentAgreement;
import ai.epic.minds.memory.AppointmentAuthority;
import ai.epic.minds.memory.AppointmentStore;
import ai.epic.minds.memory.AppointmentStore.Pending;
import ai.epic.minds.memory.AppointmentStore.State;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;

/**
 * Asks Villagers for the one walk an accepted appointment permits. SQL runs only through Persistence;
 * all eligibility reads, owner calls and callbacks run on the server-thread dispatcher.
 * Known pending agreements resume after restart. A persisted SUBMITTING record is recovered as REVIEW
 * before startup admission, never retried as a walk. No Core control or provider request exists here.
 */
public final class AppointmentKeeper implements AutoCloseable {
    public static final long POLL_PERIOD_TICKS = 200L;
    static final long RETRY_TICKS = 600L;
    private static final Map<String,Long> STARTS = Map.of("morning",2_000L,"noon",6_000L,"afternoon",9_000L);
    private static final long SET_OFF_BEFORE=500L,KEPT_FOR=1_000L;
    /** Existing storage worker owns every operation; failed acknowledgement never authorizes an owner call. */
    public interface Persistence {
        CompletableFuture<List<Pending>> pending(Instant now,int offset);
        CompletableFuture<Optional<AppointmentAuthority.Lease>> begin(Pending expected);
        CompletableFuture<Void> release(Pending expected);
        CompletableFuture<Void> resolve(Pending expected,State outcome,Optional<UUID> requestId);
    }
    private record Key(UUID character,UUID source) { }
    private record Retry(long tick,Instant expires) { }
    private final Persistence storage;
    private final AppointmentAuthority authority;
    private final Consumer<Runnable> dispatch;
    private final Supplier<Optional<ResidentActionPort>> port;
    private final Function<UUID,Optional<Long>> worldTime;
    private final Supplier<List<UUID>> permitted;
    private final Predicate<UUID> talking;
    private final Predicate<AppointmentAgreement> current;
    private final Clock clock;
    private final Consumer<String> log;
    private final Map<Key,Retry> retries=new HashMap<>();
    private long ticks;
    private int pageOffset;
    private boolean inFlight;
    private volatile boolean closed;

    public AppointmentKeeper(Persistence storage,AppointmentAuthority authority,Consumer<Runnable> dispatch,
            Supplier<Optional<ResidentActionPort>> port,Function<UUID,Optional<Long>> worldTime,
            Supplier<List<UUID>> permitted,Predicate<UUID> talking,Predicate<AppointmentAgreement> current,
            Clock clock,Consumer<String> log) {
        this.authority=Objects.requireNonNull(authority);
        this.storage=Objects.requireNonNull(storage);this.dispatch=Objects.requireNonNull(dispatch);
        this.port=Objects.requireNonNull(port);this.worldTime=Objects.requireNonNull(worldTime);
        this.permitted=Objects.requireNonNull(permitted);this.talking=Objects.requireNonNull(talking);
        this.current=Objects.requireNonNull(current);this.clock=Objects.requireNonNull(clock);this.log=Objects.requireNonNull(log);
    }
    static boolean due(String when,long worldTime) {
        long time=Math.floorMod(worldTime,24_000L),start=STARTS.get(when);
        return time>=start-SET_OFF_BEFORE && time<start+KEPT_FOR;
    }
    /** Server thread. One bounded read/admission chain at a time; no polling or blocking on JDBC. */
    public void poll() {
        ticks+=POLL_PERIOD_TICKS;
        if(closed || inFlight) return;
        Instant now=clock.instant();retries.entrySet().removeIf(entry->!entry.getValue().expires().isAfter(now));
        inFlight=true;
        try {
            Objects.requireNonNull(storage.pending(now,pageOffset)).whenComplete((pending,failure)->onServer(()->{
                if(closed) return;
                inFlight=false;
                if(failure!=null || pending==null) {write("paused","intent_read_unavailable",null);return;}
                pageOffset=pending.size()==256 && pageOffset<=Integer.MAX_VALUE-256?pageOffset+256:0;
                for(Pending value:pending) {
                    Key key=key(value);
                    // After restart, retain a full ordinary tick pause before another known-refusal retry.
                    if(value.attempts()>0) retries.putIfAbsent(key,new Retry(ticks+RETRY_TICKS,
                            value.agreement().at().plus(AppointmentAgreement.OPEN_FOR)));
                    if(retries.containsKey(key) && ticks<retries.get(key).tick()) continue;
                    if(eligible(value)) {reserve(value);break;}
                }
            }));
        } catch(RuntimeException unavailable) {inFlight=false;write("paused","intent_read_unavailable",null);}
    }
    private void reserve(Pending value) {
        inFlight=true;
        try {
            Objects.requireNonNull(storage.begin(value)).whenComplete((reserved,failure)->{
                Optional<AppointmentAuthority.Lease> ticket=reserved==null?Optional.empty():reserved;
                if(!onServer(()->{
                    if(closed) {ticket.ifPresent(authority::discard);return;}
                    if(failure!=null || ticket.isEmpty()) {
                        ticket.ifPresent(authority::discard);inFlight=false;
                        write("paused","intent_reservation_unconfirmed",value.agreement());return;
                    }
                    var lease=ticket.orElseThrow();
                    // Superseding/forgetting SQL can run before this dispatched callback reaches Paper.
                    if(!eligible(value)) {authority.discard(lease);release(value);return;}
                    if(!authority.execute(lease,value,()->submit(value))) {
                        authority.discard(lease);release(value);
                    }
                }))ticket.ifPresent(authority::discard);
            });
        } catch(RuntimeException unavailable) {inFlight=false;write("paused","intent_reservation_unconfirmed",value.agreement());}
    }
    private boolean eligible(Pending value) {
        var agreed=value.agreement();
        try {
            return !closed && agreed.at().isAfter(clock.instant().minus(AppointmentAgreement.OPEN_FOR))
                    && List.copyOf(permitted.get()).contains(agreed.playerId()) && !talking.test(agreed.actorId())
                    && current.test(agreed) && Objects.requireNonNull(worldTime.apply(agreed.actorId()))
                            .filter(time->due(agreed.meeting().when(),time)).isPresent();
        } catch(RuntimeException | LinkageError unavailable) {return false;}
    }
    private void release(Pending value) {
        try {
            Objects.requireNonNull(storage.release(value)).whenComplete((ignored,failure)->onServer(()->{
                if(closed) return;
                inFlight=false;
                if(failure!=null) write("paused","unused_reservation_unconfirmed",value.agreement());
            }));
        } catch(RuntimeException unavailable) {inFlight=false;write("paused","unused_reservation_unconfirmed",value.agreement());}
    }
    private void submit(Pending value) {
        var agreed=value.agreement();State outcome;Optional<UUID> request;String code;
        try {
            Optional<ResidentActionPort> owner=Objects.requireNonNull(port.get());
            if(owner.isEmpty()) {outcome=State.PENDING;request=Optional.empty();code="villagers_unavailable";}
            else {
                var answer=Objects.requireNonNull(owner.orElseThrow().submit(new ResidentActionPort.Ask(
                        agreed.actorId(),agreed.characterId(),agreed.playerId(),ResidentActionPort.Kind.GO_TO,
                        Optional.of(agreed.meeting().where()),Optional.empty(),List.of(),List.of(),0)));
                request=answer.requestId();outcome=answer.accepted()?State.ACCEPTED:State.PENDING;
                code=answer.accepted()?"accepted":answer.code();
            }
        } catch(RuntimeException | LinkageError unknown) {
            // A submitter can have admitted the request before losing its reply. Never issue it again.
            outcome=State.REVIEW;request=Optional.empty();code="owner_reply_unknown";
        }
        State result=outcome;String reason=code;
        retries.put(key(value),new Retry(ticks+RETRY_TICKS,agreed.at().plus(AppointmentAgreement.OPEN_FOR)));
        try {
            Objects.requireNonNull(storage.resolve(value,result,request)).whenComplete((ignored,failure)->onServer(()->{
                if(closed) return;
                inFlight=false;
                if(failure!=null) {write("review","outcome_write_unconfirmed",agreed);return;}
                if(result!=State.PENDING) retries.remove(key(value));
                write(result==State.ACCEPTED?"asked":result==State.REVIEW?"review":"refused",reason,agreed);
            }));
        } catch(RuntimeException unknown) {inFlight=false;write("review","outcome_write_unconfirmed",agreed);}
    }
    private boolean onServer(Runnable task) {
        if(closed)return false;
        try {dispatch.accept(task);return true;} catch(RuntimeException stopped) {closed=true;return false;}
    }
    private static Key key(Pending value) {return new Key(value.agreement().characterId(),value.agreement().sourceId());}
    private void write(String outcome,String code,AppointmentAgreement agreed) {
        try {log.accept("Appointment: outcome="+outcome+" code="+code+(agreed==null?"":" when="+agreed.meeting().when()
                +" character="+agreed.characterId()+" actor="+agreed.actorId()+" player="+agreed.playerId()));}
        catch(RuntimeException ignored) { /* Logs cannot change admission truth. */ }
    }
    @Override public void close() {closed=true;authority.revokeAll();retries.clear();}
}
