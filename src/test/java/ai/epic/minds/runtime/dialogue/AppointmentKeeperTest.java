package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.minds.memory.*;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Actual SQL plus controlled async acknowledgement; no server, navigation or provider. */
final class AppointmentKeeperTest {
    private final UUID actor=UUID.randomUUID(),character=UUID.randomUUID(),player=UUID.randomUUID();
    private final Instant start=Instant.parse("2026-11-17T16:00:00Z");
    private Instant now=start;
    private JdbcCharacterMemoryRepository repository;
    private JdbcAppointmentStore store;
    private final List<ResidentActionPort.Ask> asked=new ArrayList<>();
    private final List<String> logs=new ArrayList<>();
    private boolean permitted=true,talking,current=true,throwOwner,failOutcome,failBegin,delayBegin;
    private long time=6_000L;
    private String refusal="";
    private AppointmentStore.Pending held;
    private CompletableFuture<Optional<AppointmentAuthority.Lease>> beginReply;
    private java.util.function.IntFunction<List<AppointmentStore.Pending>> pageOverride;
    private final Clock clock=new Clock() {
        @Override public java.time.ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(java.time.ZoneId zone){return this;}
        @Override public Instant instant(){return now;}
    };
    private final ResidentActionPort owner=new ResidentActionPort() {
        public PreparedApproval prepareApproval(Ask ask) { return PreparedApproval.refused("not_available"); }
        public Optional<Approval> decideApproval(ApprovalOffer offer, UUID player, boolean agree) { return Optional.empty(); }
        public Optional<Approval> approval(ApprovalOffer offer) { return Optional.empty(); }

        @Override public Optional<Offer> offer(UUID actorId,UUID playerId){return Optional.empty();}
        @Override public Answer submit(Ask ask) {
            asked.add(ask);
            if(throwOwner) throw new IllegalStateException("fixture lost reply after admission");
            return refusal.isEmpty()?Answer.accepted(UUID.randomUUID(),"accepted"):Answer.refused(refusal);
        }
        @Override public Optional<Progress> progress(UUID requestId){return Optional.empty();}
        @Override public void cancel(UUID requestId){fail("Minds must not cancel owner requests");}
    };
    private final AppointmentKeeper.Persistence persistence=new AppointmentKeeper.Persistence() {
        @Override public CompletableFuture<List<AppointmentStore.Pending>> pending(Instant at,int offset) {
            try{return CompletableFuture.completedFuture(pageOverride==null?store.pending(at,256,offset):pageOverride.apply(offset));}
            catch(SQLException failure){return CompletableFuture.failedFuture(failure);}
        }
        @Override public CompletableFuture<Optional<AppointmentAuthority.Lease>> begin(AppointmentStore.Pending expected) {
            held=expected;
            if(failBegin)return CompletableFuture.failedFuture(new SQLException("fixture unavailable acknowledgement"));
            if(delayBegin){beginReply=new CompletableFuture<>();return beginReply;}
            try{return CompletableFuture.completedFuture(store.begin(expected));}
            catch(SQLException failure){return CompletableFuture.failedFuture(failure);}
        }
        @Override public CompletableFuture<Void> release(AppointmentStore.Pending expected) {
            try{store.release(expected);return CompletableFuture.completedFuture(null);}
            catch(SQLException failure){return CompletableFuture.failedFuture(failure);}
        }
        @Override public CompletableFuture<Void> resolve(AppointmentStore.Pending expected,AppointmentStore.State outcome,Optional<UUID> request) {
            if(failOutcome)return CompletableFuture.failedFuture(new SQLException("fixture outcome not acknowledged"));
            try{store.resolve(expected,outcome,request);return CompletableFuture.completedFuture(null);}
            catch(SQLException failure){return CompletableFuture.failedFuture(failure);}
        }
    };
    @BeforeEach void setup() throws Exception {
        var data=new JdbcDataSource();data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository=new JdbcCharacterMemoryRepository(data,()->{});repository.initializeSchema();store=new JdbcAppointmentStore(data,repository.appointmentAuthority());
    }
    private AppointmentKeeper keeper() {return keeper(Runnable::run);}
    private AppointmentKeeper keeper(java.util.function.Consumer<Runnable> dispatch) {
        return new AppointmentKeeper(persistence,repository.appointmentAuthority(),dispatch,()->Optional.of(owner),id->Optional.of(time),
                ()->permitted?List.of(player):List.of(),id->talking,agreement->current,clock,logs::add);
    }
    private void agree(String where,String when,int second) throws SQLException {
        var at=start.plusSeconds(second);
        repository.remember(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,at),AppointmentAgreement.line(new ConversationRecollection.Meeting(where,when)),
                at,Optional.of(player),Optional.of(AppointmentAgreement.TOPIC),false,Optional.empty()),32);
    }
    @Test void oneWalkAtItsHourWithExactOriginalIdentityAndNoConsentOrCoreControl() throws Exception {
        agree("the bell","noon",0);var keeper=keeper();time=3_000;keeper.poll();assertTrue(asked.isEmpty());
        time=5_800;keeper.poll();assertEquals(1,asked.size());var ask=asked.getFirst();
        assertEquals(actor,ask.actorId());assertEquals(character,ask.characterId());assertEquals(player,ask.playerId());
        assertEquals(ResidentActionPort.Kind.GO_TO,ask.kind());assertEquals(Optional.of("the bell"),ask.place());
        assertTrue(ask.playerGives().isEmpty() && ask.residentGives().isEmpty());
        for(int i=0;i<20;i++)keeper.poll();assertEquals(1,asked.size());
    }
    @Test void playerPermissionTalkAndKnownRefusalRetryBoundsRemain() throws Exception {
        agree("home","noon",0);var keeper=keeper();permitted=false;keeper.poll();permitted=true;talking=true;keeper.poll();
        assertTrue(asked.isEmpty());talking=false;refusal="player_too_far";
        for(int i=0;i<30;i++)keeper.poll();assertEquals(3,asked.size());
        assertTrue(logs.stream().allMatch(line->line.contains("outcome=refused")));
    }
    @Test void restartResumesOnlyKnownPendingAndNeverRepeatsAcceptedWalk() throws Exception {
        agree("home","noon",0);var first=keeper();time=3_000;first.poll();first.close();
        store.recover();var next=keeper();time=6_000;next.poll();assertEquals(1,asked.size());next.close();
        store.recover();keeper().poll();assertEquals(1,asked.size());
    }
    @Test void lostOwnerReplyBecomesReviewInsteadOfThreePhysicalSubmissions() throws Exception {
        agree("home","noon",0);throwOwner=true;var keeper=keeper();
        for(int i=0;i<30;i++)keeper.poll();assertEquals(1,asked.size());assertTrue(store.pending(now,8, 0).isEmpty());
        store.recover();keeper().poll();assertEquals(1,asked.size());assertTrue(logs.getFirst().contains("owner_reply_unknown"));
    }
    @Test void eligibilityIsRecheckedAfterSqlAndUnusedReservationDoesNotSpendAnAttempt() throws Exception {
        agree("home","noon",0);delayBegin=true;var keeper=keeper();keeper.poll();permitted=false;
        var lease=store.begin(held).orElseThrow();beginReply.complete(Optional.of(lease));assertTrue(asked.isEmpty());
        assertEquals(0,store.pending(now,8, 0).getFirst().attempts());
        permitted=true;delayBegin=false;keeper.poll();assertEquals(1,asked.size());
    }
    @Test void noSubmissionBeforeAcknowledgedIntentAndServerDispatch() throws Exception {
        agree("home","noon",0);var main=new ArrayDeque<Runnable>();var keeper=keeper(main::add);keeper.poll();
        assertTrue(asked.isEmpty());main.removeFirst().run();assertTrue(asked.isEmpty(),"begin reply must dispatch back too");
        main.removeFirst().run();assertEquals(1,asked.size());while(!main.isEmpty())main.removeFirst().run();
    }
    @Test void shutdownAfterReservationPreventsLateOwnerCallAndStartupReviewsIt() throws Exception {
        agree("home","noon",0);delayBegin=true;var keeper=keeper();keeper.poll();keeper.close();
        var lease=store.begin(held).orElseThrow();beginReply.complete(Optional.of(lease));assertTrue(asked.isEmpty());store.recover();
        delayBegin=false;keeper().poll();assertTrue(asked.isEmpty());
    }
    @Test void failedOutcomeWriteCannotCauseARepeatedWalk() throws Exception {
        agree("home","noon",0);failOutcome=true;var keeper=keeper();for(int i=0;i<30;i++)keeper.poll();
        assertEquals(1,asked.size());assertTrue(logs.getFirst().contains("outcome_write_unconfirmed"));
        store.recover();failOutcome=false;keeper().poll();assertEquals(1,asked.size());
    }
    @Test void failedAdmissionAcknowledgementNeverAuthorizesSubmit() throws Exception {
        agree("home","noon",0);failBegin=true;keeper().poll();assertTrue(asked.isEmpty());
        assertEquals(0,store.pending(now,8, 0).getFirst().attempts());
    }
    @Test void newerAgreementCommittedBeforeDelayedAdmissionCallbackCannotSubmitTheOldPlace() throws Exception {
        agree("old bell","noon",0);delayBegin=true;var keeper=keeper();keeper.poll();
        var lease=store.begin(held).orElseThrow();
        agree("new well","noon",1); // This actual transaction supersedes the already-reserved old intent.
        beginReply.complete(Optional.of(lease));
        assertTrue(asked.isEmpty(),"old asynchronous acknowledgement is no longer authority to request its place");
        delayBegin=false;keeper.poll();assertEquals(List.of(Optional.of("new well")),asked.stream().map(ResidentActionPort.Ask::place).toList());
    }

    @Test void wholePersonForgettingBeforeDelayedAckAlsoRevokesItsOldAdmission() throws Exception {
        agree("old bell","noon",0);delayBegin=true;var keeper=keeper();keeper.poll();var lease=store.begin(held).orElseThrow();
        for(int i=0;i<64;i++)repository.remember(new ActorMemoryEntry(actor,character,
                new ActorMemorySource(UUID.randomUUID(),ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,now),
                "Another traveller spoke.",now,Optional.of(UUID.randomUUID()),Optional.of("other"),false,Optional.empty()),1);
        beginReply.complete(Optional.of(lease));assertTrue(asked.isEmpty());
        delayBegin=false;keeper.poll();assertTrue(asked.isEmpty());
    }

    @Test void boundedOldUnavailablePageCannotStarveALaterEligibleAgreement() throws Exception {
        agree("home","noon",0);var actual=store.pending(now,8,0).getFirst();
        List<AppointmentStore.Pending> older=new ArrayList<>();
        for(int i=0;i<256;i++)older.add(new AppointmentStore.Pending(new AppointmentAgreement(UUID.randomUUID(),
                UUID.randomUUID(),UUID.randomUUID(),player,new ConversationRecollection.Meeting("home","morning"),start),0));
        List<Integer> offsets=new ArrayList<>();
        pageOverride=offset->{offsets.add(offset);return offset==0?older:List.of(actual);};
        var keeper=keeper();keeper.poll();assertTrue(asked.isEmpty());keeper.poll();assertEquals(1,asked.size());
        assertEquals(List.of(0,256),offsets);
    }
    @Test void currentIncarnationAndExpiryAreRequiredAndNewerAgreementSupersedesOlder() throws Exception {
        agree("old bell","noon",0);agree("new well","noon",1);var keeper=keeper();current=false;keeper.poll();assertTrue(asked.isEmpty());
        current=true;keeper.poll();assertEquals(Optional.of("new well"),asked.getFirst().place());
        agree("home","noon",2);now=start.plus(AppointmentAgreement.OPEN_FOR).plusSeconds(2);keeper.poll();assertEquals(1,asked.size());
        assertTrue(AppointmentKeeper.due("afternoon",8_600L));assertFalse(AppointmentKeeper.due("afternoon",10_000L));
    }
}
