package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Sees that every village a player talks in has a name: left alone if it has one, named by a model
 * once if it has not (on who names the villages: "A model writes them").
 *
 * <p>{@link TurnKnowledge} calls {@link #want} for the resident of each turn, so a village is
 * looked at only when a player who may talk with residents is talking with one of its people.
 * Nothing waits for a name: the conversation goes ahead and its later turns read the name from
 * the village's owner like any other fact of the village ({@link VillageKnowledge}). This owner
 * keeps no name itself. {@link VillageNamePort} describes the village and stores the name;
 * {@link VillageNamePrompt} makes the request and decides in code whether a reply is a name that
 * may be kept, which includes its being unlike every other village's.
 *
 * <p>Naming spends money nobody asked for by speaking, so it is slow and bounded: one village is
 * in the naming at a time, a request starts no sooner than {@link #WRITE_INTERVAL_MILLIS} after
 * the last, and a village whose request failed, whose name was refused or could not be stored is
 * left alone for {@link #RETRY_MILLIS}. A village is not described at all while another is being
 * named or the interval runs, and a village once seen with a name is not looked at again while
 * this owner lives (at most {@link #MAX_NAMED} are remembered), unless {@link VillageRenaming} changes
 * its name at somebody's word ({@link #forget}): one left without a name is then named afresh at the
 * next talk, and unlike the name it had. The request is made outside the
 * conversation (the supplied generator charges it to the actor and the server), so a talk that
 * ends does not waste it.
 *
 * <p>Each village named, found named meanwhile or failed leaves one operator line:
 * {@code Village name: outcome=<written|kept|failed> code=<detail> village=<key> actor=<uuid>},
 * ending in {@code name=<the name>} when one was written, which is safe to print because it has
 * passed {@link VillageNamePrompt#accepted}. Calls are made on the server thread; the provider's result
 * arrives on another thread and returns through the supplied dispatcher before the port is used
 * again. State is guarded by this object's monitor.
 */
public final class VillageNames {
    /** Villages remembered as named. */
    static final int MAX_NAMED = 256;
    /** Milliseconds between the starts of two naming requests: one a minute at most. */
    static final long WRITE_INTERVAL_MILLIS = 60_000;
    /** Milliseconds a village is left alone after it could not be named. */
    static final long RETRY_MILLIS = 600_000;

    private final Supplier<Optional<VillageNamePort>> ports;
    private final Function<LanguageModelRequest, CompletableFuture<LanguageModelResult>> generate;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final LongSupplier clockMillis;
    private final Consumer<String> log;
    private final Set<String> named = new HashSet<>();
    private final Map<String, Long> leftAloneUntil = new HashMap<>();
    /** Names an operator threw away, by village, which a new name must be unlike. */
    private final Map<String, List<String>> discarded = new HashMap<>();
    private String naming;
    private long lastRequestStarted = Long.MIN_VALUE / 2;

    /**
     * @param ports the village owner's port, resolved at each use so a lost provider names nothing
     * @param generate submits a request outside any conversation and answers with its result
     * @param dispatchMain posts work to the server thread
     * @param clockMillis a millisecond clock, used only for the pacing and retry intervals
     * @param log receives one operator line for each village named, found named or failed
     */
    public VillageNames(Supplier<Optional<VillageNamePort>> ports,
                        Function<LanguageModelRequest, CompletableFuture<LanguageModelResult>> generate,
                        Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, LongSupplier clockMillis,
                        Consumer<String> log) {
        this.ports = Objects.requireNonNull(ports, "ports");
        this.generate = Objects.requireNonNull(generate, "generate");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** An owner that names nothing: villages keep whatever name they have. */
    public static VillageNames none() {
        return new VillageNames(Optional::empty,
                request -> CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, "disabled")),
                Runnable::run, () -> false, () -> 0L, line -> { });
    }

    /**
     * Asks for this resident's village to have a name. Returns at once; does nothing off the
     * server thread, while another village is being named or the interval runs, for a village
     * known to be named or left alone after a failure, and when the village's owner cannot
     * describe it now.
     */
    public void want(VillagerMindContext resident) {
        Objects.requireNonNull(resident, "resident");
        long now = clockMillis.getAsLong();
        synchronized (this) {
            if (!serverThread.getAsBoolean() || naming != null || now - lastRequestStarted < WRITE_INTERVAL_MILLIS
                    || settled(resident.village(), now)) {
                return;
            }
        }
        Optional<VillageNamePort.Facts> described = port().flatMap(port -> describe(port, resident.actorId()));
        if (described.isEmpty()) {
            return; // Not a failure: the village cannot be described now and is asked for at the next turn.
        }
        VillageNamePort.Facts village;
        synchronized (this) {
            VillageNamePort.Facts read = described.orElseThrow();
            if (read.name().isPresent()) {
                remember(read.villageKey());
                return;
            }
            if (naming != null || settled(read.villageKey(), now)) {
                return;
            }
            naming = read.villageKey();
            lastRequestStarted = now;
            village = withDiscarded(read);
        }
        try {
            Objects.requireNonNull(generate.apply(VillageNamePrompt.request(resident.actorId(), village)), "generate")
                    .whenComplete((result, failure) -> post(() -> answered(resident.actorId(), village, result, failure),
                            village.villageKey()));
        } catch (RuntimeException failure) {
            fail(village.villageKey(), "request_failed", resident.actorId());
        }
    }

    /**
     * Takes note that {@link VillageRenaming} changed a village's name: the village is no longer held
     * to be named or left alone, so the next turn of a talk with one of its residents looks at it
     * again. One left without a name is then named afresh, and the name it had is kept out of the
     * running so that the same one is not written again.
     *
     * @param formerName the name that was thrown away; empty when the village was given one instead
     */
    public synchronized void forget(String villageKey, Optional<String> formerName) {
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(formerName, "formerName");
        named.remove(villageKey);
        leftAloneUntil.remove(villageKey);
        formerName.ifPresent(name -> {
            if (discarded.size() >= MAX_NAMED) {
                discarded.clear();
            }
            discarded.computeIfAbsent(villageKey, key -> new ArrayList<>()).add(name);
        });
    }

    /** Whether nothing more is to be done for a village now: it is known named, or left alone. Guarded by this. */
    private boolean settled(String villageKey, long now) {
        return named.contains(villageKey) || leftAloneUntil.getOrDefault(villageKey, Long.MIN_VALUE) > now;
    }

    private void answered(UUID actorId, VillageNamePort.Facts village, LanguageModelResult result, Throwable failure) {
        String key = village.villageKey();
        if (failure != null || result == null || result.status() != LanguageModelResult.Status.COMPLETED) {
            fail(key, result == null || result.reason().isBlank() ? "request_failed" : code(result.reason()), actorId);
            return;
        }
        Optional<String> name = VillageNamePrompt.accepted(result.text(), village.namesTaken());
        if (name.isEmpty()) {
            fail(key, "name_refused", actorId);
            return;
        }
        Optional<String> standing = port().flatMap(port -> store(port, key, name.orElseThrow()));
        if (standing.isEmpty()) {
            fail(key, "store_failed", actorId);
            return;
        }
        synchronized (this) {
            remember(key);
            leftAloneUntil.remove(key);
        }
        release(key);
        if (standing.orElseThrow().equals(name.orElseThrow())) {
            line("written", "stored", key, actorId, " name=" + name.orElseThrow());
        } else {
            // It was named while the request was out: that name stands and this one is dropped.
            line("kept", "already_named", key, actorId, "");
        }
    }

    /** The village with the names an operator threw away for it counted among those taken. Guarded by this. */
    private VillageNamePort.Facts withDiscarded(VillageNamePort.Facts village) {
        List<String> thrownAway = discarded.get(village.villageKey());
        if (thrownAway == null) {
            return village;
        }
        List<String> taken = new ArrayList<>(village.namesTaken());
        taken.addAll(thrownAway);
        return new VillageNamePort.Facts(village.villageKey(), village.name(), village.biomeKey(), village.blocksAboveSea(),
                village.residents(), village.trades(), village.houses(), village.fields(), village.quarry(), village.wall(),
                village.meetingWell(), village.nearest(), taken);
    }

    /** Guarded by this. */
    private void remember(String villageKey) {
        if (named.size() >= MAX_NAMED) {
            named.clear(); // A cleared village is read once more and found named.
        }
        named.add(villageKey);
    }

    private void fail(String villageKey, String code, UUID actorId) {
        synchronized (this) {
            if (leftAloneUntil.size() >= MAX_NAMED) {
                leftAloneUntil.clear();
            }
            leftAloneUntil.put(villageKey, clockMillis.getAsLong() + RETRY_MILLIS);
        }
        release(villageKey);
        line("failed", code, villageKey, actorId, "");
    }

    private synchronized void release(String villageKey) {
        if (villageKey.equals(naming)) {
            naming = null;
        }
    }

    private Optional<VillageNamePort> port() {
        try {
            return Objects.requireNonNull(ports.get(), "port");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private static Optional<VillageNamePort.Facts> describe(VillageNamePort port, UUID actorId) {
        try {
            return Objects.requireNonNull(port.describe(actorId), "facts");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private static Optional<String> store(VillageNamePort port, String villageKey, String name) {
        try {
            return Objects.requireNonNull(port.store(villageKey, name), "stored");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** Runs a continuation on the server thread; a refused post leaves the village to be asked for again. */
    private void post(Runnable continuation, String villageKey) {
        try {
            dispatchMain.accept(continuation);
        } catch (RuntimeException refused) {
            release(villageKey);
        }
    }

    private void line(String outcome, String code, String villageKey, UUID actorId, String detail) {
        try {
            log.accept("Village name: outcome=" + outcome + " code=" + code + " village=" + villageKey + " actor="
                    + actorId + detail);
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a village is called.
        }
    }

    /** A provider or spend reason as one bounded lowercase word. */
    private static String code(String reason) {
        String word = reason.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        return word.length() > 48 ? word.substring(0, 48) : word;
    }
}
