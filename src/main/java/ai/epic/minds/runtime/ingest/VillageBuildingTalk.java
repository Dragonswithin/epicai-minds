package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.runtime.dialogue.VillageKnowledge;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort.Village;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What a resident knows, as village talk, of building in its own village that it did not witness
 * ("Own village, while it lived there").
 *
 * <p>{@code TurnKnowledge} calls {@link #want} for the resident a player is talking with, on the
 * server thread. This owner then reads Core's block log through the {@link BlockActivityPort}
 * around that resident's village centre, {@value #RADIUS_BLOCKS} blocks, for the time since its
 * character was recorded there ({@link VillagerMindContext#recordedAt}) or, when it has been read
 * for before, since the moment that read reached, and never more than {@link #FARTHEST_BACK}: so
 * it learns nothing of what was done before it came, and nothing twice. Each player who changed
 * at least {@value #MIN_CHANGES} blocks there becomes one memory of that character about that
 * player, worded in code like a witnessed deed ({@code "A player was building with oak planks by
 * the village bell, folk here say."}), with the player as its counterpart, the topic
 * {@link ActorMemoryEntry#VILLAGE_TALK_TOPIC} and no name, through the same
 * {@link ObservedMemoryPort} as every event memory. So the builder is worded for each listener by
 * the name the resident knows them by, or as a stranger, and whether it is told at all is
 * {@code TurnMemories}' gossip rule; no account name reaches this owner or any request. Its
 * topic has a prompt show it as what folk say, never as something the resident saw or had done
 * to it ({@code WitnessedDeed.villageTalk}).
 *
 * <p>Bounds: at most one read in flight for the whole server, a village read at most once each
 * {@link #VILLAGE_REST}, a window shorter than {@link #SHORTEST_WINDOW} not read, at most
 * {@value #MAX_PLAYERS} players a read, and a read still unanswered after {@link #LONGEST_READ}
 * given up. It asks no model and so spends nothing. A memory's source id is made from the
 * character, the player and the times of their first and last change, so a read that covers the
 * same work again stores nothing new. Where a read reached is kept per character as an
 * {@link IngestionCursor} under {@code building/<character>}, whose sequence is that moment in
 * epoch milliseconds, saved only after every memory of the read was stored; a failed write leaves
 * the cursor where it was, to be read again.
 *
 * <p>Each read leaves one operator line: {@code Village building: outcome=<read|refused|failed|
 * lost> code=<code> players=<n> stored=<n> village=<key> character=<uuid>}: how many players the
 * read reported and how many memories were handed to storage, with no block, place or player in
 * it. State is touched on the server thread only; storage futures hand their results
 * back through the supplied dispatcher. Nothing blocks and no failure is thrown to the caller.
 */
public final class VillageBuildingTalk {
    /** The radius read around a village's centre, Core's widest. */
    public static final int RADIUS_BLOCKS = 32;
    /** The furthest back a read looks, Core's longest. */
    static final Duration FARTHEST_BACK = Duration.ofDays(30);
    /** The least time between two reads of one village. */
    static final Duration VILLAGE_REST = Duration.ofMinutes(10);
    /** A window shorter than this is not worth a read. */
    static final Duration SHORTEST_WINDOW = Duration.ofMinutes(1);
    /** How long a read may stay unanswered before it is given up. */
    static final Duration LONGEST_READ = Duration.ofMinutes(2);
    /** The fewest changes of one player for them to be talked of: the same as for a witnessed account. */
    static final int MIN_CHANGES = CoreEventMemoryPolicy.MIN_WITNESSED_CHANGES;
    /** The most players one read reports, Core's most. */
    static final int MAX_PLAYERS = 8;
    /** What the place is called when the resident has no better word for it. */
    static final String IN_THE_VILLAGE = "in the village";
    private static final String CURSOR = "building/";

    private final BlockActivityPort blocks;
    private final Function<UUID, Optional<Village>> villageOf;
    private final ObservedMemoryPort memory;
    private final Consumer<Runnable> dispatch;
    private final BooleanSupplier serverThread;
    private final Clock clock;
    private final Consumer<String> log;
    private final Map<String, Instant> villageAsked = new HashMap<>();
    private Pending pending;

    /**
     * @param blocks Core's block log
     * @param villageOf the village the resident with this Core actor id lives in, from Villagers
     * @param memory where memories and cursors are stored
     * @param dispatch runs a task on the server thread
     * @param serverThread whether the caller is on the server thread
     * @param log receives the operator line of each read
     */
    public VillageBuildingTalk(BlockActivityPort blocks, Function<UUID, Optional<Village>> villageOf,
                               ObservedMemoryPort memory, Consumer<Runnable> dispatch, BooleanSupplier serverThread,
                               Clock clock, Consumer<String> log) {
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.villageOf = Objects.requireNonNull(villageOf, "villageOf");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** One read under way: for whom, of which village and from when. */
    private static final class Pending {
        final VillagerMindContext resident;
        final Village village;
        final Instant asked;
        Instant from;
        Instant to;
        UUID readId;

        Pending(VillagerMindContext resident, Village village, Instant asked) {
            this.resident = resident;
            this.village = village;
            this.asked = asked;
        }
    }

    /**
     * Asks for what this resident may have heard of building in its village since it was last
     * read for, unless a bound says not now. Server thread.
     */
    public void want(VillagerMindContext resident) {
        Objects.requireNonNull(resident, "resident");
        if (!serverThread.getAsBoolean() || pending != null || resident.recordedAt().isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Instant last = villageAsked.get(resident.village());
        if (last != null && now.isBefore(last.plus(VILLAGE_REST))) {
            return;
        }
        Optional<Village> village;
        try {
            village = villageOf.apply(resident.actorId());
        } catch (RuntimeException | LinkageError failure) {
            return;
        }
        if (village.isEmpty()) {
            return;
        }
        villageAsked.put(resident.village(), now);
        Pending started = new Pending(resident, village.orElseThrow(), now);
        pending = started;
        CompletableFuture<Optional<IngestionCursor>> cursor;
        try {
            cursor = memory.loadCursor(cursorOf(resident.characterId()));
        } catch (RuntimeException failure) {
            cursor = CompletableFuture.failedFuture(failure);
        }
        cursor.whenComplete((reached, failure) -> dispatch.accept(() -> begin(started,
                failure == null ? reached : Optional.empty(), failure != null)));
    }

    /** Polls the read under way and stores what it found. Server thread, about once a second. */
    public void sweep() {
        Pending read = pending;
        if (!serverThread.getAsBoolean() || read == null || read.readId == null) {
            return;
        }
        Optional<BlockActivityPort.Read> answer;
        try {
            answer = blocks.read(read.readId);
        } catch (RuntimeException | LinkageError failure) {
            answer = Optional.empty();
        }
        if (answer.isEmpty()) {
            end(read, "lost", "read_not_found", 0, 0);
            return;
        }
        BlockActivityPort.Read got = answer.orElseThrow();
        switch (got.state()) {
            case READING -> {
                if (clock.instant().isAfter(read.asked.plus(LONGEST_READ))) {
                    end(read, "lost", "read_too_slow", 0, 0);
                }
            }
            case FAILED -> end(read, "failed", got.code(), 0, 0);
            case COMPLETE -> store(read, got);
        }
    }

    private void begin(Pending read, Optional<IngestionCursor> reached, boolean cursorFailed) {
        if (pending != read) {
            return;
        }
        if (cursorFailed) {
            end(read, "failed", "cursor_unreadable", 0, 0);
            return;
        }
        Instant now = clock.instant();
        Instant from = read.resident.recordedAt().orElseThrow();
        if (reached.isPresent()) {
            Instant cursor = Instant.ofEpochMilli(reached.orElseThrow().sequence());
            from = cursor.isAfter(from) ? cursor : from;
        }
        Instant farthest = now.minus(FARTHEST_BACK);
        from = from.isBefore(farthest) ? farthest : from;
        if (Duration.between(from, now).compareTo(SHORTEST_WINDOW) < 0) {
            pending = null; // Read a moment ago: nothing to say, and nothing to log.
            return;
        }
        read.from = from;
        read.to = now;
        BlockActivityPort.Started started;
        try {
            started = blocks.start(read.village.worldId(), read.village.centerX(), read.village.centerY(),
                    read.village.centerZ(), RADIUS_BLOCKS, Duration.between(from, now), MAX_PLAYERS);
        } catch (RuntimeException | LinkageError failure) {
            started = new BlockActivityPort.Started(Optional.empty(), "block_activity_failed");
        }
        if (started.readId().isEmpty()) {
            end(read, "refused", started.code(), 0, 0);
            return;
        }
        read.readId = started.readId().orElseThrow();
    }

    private void store(Pending read, BlockActivityPort.Read got) {
        VillagerMindContext resident = read.resident;
        List<CompletableFuture<?>> writes = new ArrayList<>();
        for (BlockActivityPort.Work work : got.work()) {
            // Only what was done after it came; a read's totals may begin a moment before its window.
            if (work.placed() + work.broken() < MIN_CHANGES || work.last().isBefore(read.from)) {
                continue;
            }
            String where;
            try {
                where = VillageKnowledge.spot(read.village, resident.characterId(), work.x(), work.y(), work.z())
                        .filter(place -> !place.isBlank()).orElse(IN_THE_VILLAGE);
            } catch (RuntimeException failure) {
                where = IN_THE_VILLAGE;
            }
            try {
                writes.add(memory.rememberObserved(resident.actorId(), resident.characterId(), source(resident, work),
                        line(work, where), Optional.of(work.playerId()), Optional.of(ActorMemoryEntry.VILLAGE_TALK_TOPIC)));
            } catch (RuntimeException failure) {
                writes.add(CompletableFuture.failedFuture(failure));
            }
        }
        int players = got.work().size();
        int stored = writes.size();
        Instant reachedTo = read.to;
        UUID character = resident.characterId();
        end(read, "read", got.code(), players, stored);
        CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).thenCompose(ignored ->
                memory.saveCursor(cursorOf(character), new IngestionCursor(character, reachedTo.toEpochMilli())))
                .exceptionally(failure -> null); // The cursor stays; the next read covers it again, storing no repeat.
    }

    /** The line a resident keeps of one player's work in its village, with that player unnamed. */
    static String line(BlockActivityPort.Work work, String where) {
        return "A player was " + CoreEventMemoryPolicy.work(work.placed(), work.broken(), work.blockKeys()) + " "
                + where + ", folk here say.";
    }

    /** The source of one memory: the same character, player and stretch of work are the same memory. */
    static ActorMemorySource source(VillagerMindContext resident, BlockActivityPort.Work work) {
        UUID id = UUID.nameUUIDFromBytes(("epicai-minds/village-building/" + resident.characterId() + "/"
                + work.playerId() + "/" + work.first().toEpochMilli() + "/" + work.last().toEpochMilli())
                .getBytes(StandardCharsets.UTF_8));
        return new ActorMemorySource(id, ActorMemorySource.Kind.OBSERVED_EVENT, work.last());
    }

    static String cursorOf(UUID characterId) {
        return CURSOR + characterId;
    }

    private void end(Pending read, String outcome, String code, int players, int stored) {
        if (pending == read) {
            pending = null;
        }
        try {
            log.accept("Village building: outcome=" + outcome + " code=" + code + " players=" + players + " stored="
                    + stored + " village=" + read.resident.village() + " character=" + read.resident.characterId());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a resident knows.
        }
    }
}
