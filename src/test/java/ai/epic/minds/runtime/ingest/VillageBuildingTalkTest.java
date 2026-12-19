package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link VillageBuildingTalk} with stand-ins for Core's block log, Villagers' village and
 * the memory store: that a read covers the village centre's 32 blocks from when the resident came,
 * or from where its last read reached, and never more than 30 days back; that each player with
 * enough changes becomes one unnamed memory of that resident about that player, worded by the
 * resident's own places, stored like a witnessed deed, and that the cursor then moves; that the
 * bounds hold (one read at a time, one a village each ten minutes, no window under a minute, a
 * slow read given up); and that a refusal or failure is logged and stores nothing. No Core, no
 * database and no model.
 */
final class VillageBuildingTalkTest {
    private static final UUID WORLD = new UUID(5, 5);
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final UUID GARRICK = new UUID(2, 1);
    private static final UUID ANA = new UUID(2, 2);
    private static final Instant NOON = Instant.parse("2026-11-14T12:00:00Z");
    private static final Instant CAME = NOON.minus(Duration.ofDays(2));

    private final Blocks blocks = new Blocks();
    private final Memory memory = new Memory();
    private final List<Runnable> dispatched = new ArrayList<>();
    private final List<String> log = new ArrayList<>();
    private final MutableClock clock = new MutableClock(NOON);
    private final VillagePlacesPort.Village village = new VillagePlacesPort.Village(WORLD, 100, 64, 200, 48, 24, false,
            List.of(new VillagePlacesPort.Place("the village bell", 100, 64, 190, Optional.empty())));
    private final VillageBuildingTalk talk = new VillageBuildingTalk(blocks,
            actor -> actor.equals(ACTOR) ? Optional.of(village) : Optional.empty(), memory, dispatched::add,
            () -> true, clock, log::add);

    @Test
    void aReadCoversTheVillageSinceTheResidentCameAndKeepsEachBuilderUnnamed() {
        talk.want(resident(CAME));
        run();

        assertEquals(List.of("start 100.0,64.0,200.0 r32 since PT48H max8"), blocks.started);
        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.COMPLETE, "read", List.of(
                work(GARRICK, 20, 2, "minecraft:oak_planks", 101, 64, 191, NOON.minusSeconds(3_600)),
                work(ANA, 1, 1, "minecraft:dirt", 120, 64, 220, NOON.minusSeconds(600)),
                work(new UUID(2, 3), 0, 9, "minecraft:stone", 130, 64, 230, NOON.minusSeconds(60))));
        talk.sweep();

        assertEquals(List.of(
                "A player was building with oak planks by the village bell, folk here say.|" + GARRICK + "|village_talk",
                "A player was breaking stone in the village, folk here say.|" + new UUID(2, 3) + "|village_talk"),
                memory.lines, "one who changed too few blocks is not talked of");
        assertTrue(memory.lines.stream().noneMatch(line -> line.contains("Garrick")), "no name is ever stored");
        assertEquals(ActorMemorySource.Kind.OBSERVED_EVENT, memory.sources.getFirst().kind(), "stored like a deed");
        assertEquals(Map.of("building/" + CHARACTER, new IngestionCursor(CHARACTER, NOON.toEpochMilli())), memory.cursors);
        assertEquals(List.of("Village building: outcome=read code=read players=3 stored=2 village=v1 character="
                + CHARACTER), log);
    }

    @Test
    void aLaterReadStartsWhereTheLastReachedAndNeverReachesBeforeThirtyDays() {
        memory.cursors.put("building/" + CHARACTER, new IngestionCursor(CHARACTER, NOON.minusSeconds(1_800).toEpochMilli()));
        talk.want(resident(CAME));
        run();
        assertEquals(List.of("start 100.0,64.0,200.0 r32 since PT30M max8"), blocks.started);

        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.COMPLETE, "read", List.of());
        talk.sweep();
        clock.now = NOON.plus(Duration.ofMinutes(11));
        talk.want(resident(NOON.minus(Duration.ofDays(400))));
        run();
        assertEquals("start 100.0,64.0,200.0 r32 since PT11M max8", blocks.started.getLast(),
                "the cursor moved to where the last read reached");

        memory.cursors.clear();
        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.COMPLETE, "read", List.of());
        talk.sweep();
        memory.cursors.clear();
        clock.now = NOON.plus(Duration.ofMinutes(22));
        talk.want(resident(NOON.minus(Duration.ofDays(400))));
        run();
        assertEquals("start 100.0,64.0,200.0 r32 since PT720H max8", blocks.started.getLast(), "thirty days at most");
    }

    @Test
    void oneReadAtATimeOneAVillageEachTenMinutesAndNoWindowUnderAMinute() {
        talk.want(resident(CAME));
        talk.want(resident(CAME));
        run();
        assertEquals(1, blocks.started.size(), "one in flight");
        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.COMPLETE, "read", List.of());
        talk.sweep();

        clock.now = NOON.plus(Duration.ofMinutes(9));
        talk.want(resident(CAME));
        run();
        assertEquals(1, blocks.started.size(), "the village rests ten minutes");

        clock.now = NOON.plus(Duration.ofMinutes(10));
        memory.cursors.put("building/" + CHARACTER, new IngestionCursor(CHARACTER, clock.now.minusSeconds(30).toEpochMilli()));
        talk.want(resident(CAME));
        run();
        assertEquals(1, blocks.started.size(), "half a minute is not worth a read");

        talk.want(resident(Optional.empty()));
        talk.want(new VillagerMindContext(new UUID(9, 9), CHARACTER, "Bob", "farmer", "male", "v2", "DAY",
                Optional.empty(), ApiOutcome.NOT_FOUND, "missing", "Farmer", List.of(),
                VillagerMindContext.Wishlist.NOT_READ, Optional.of(CAME), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN));
        run();
        assertEquals(1, blocks.started.size(), "nor without a recorded arrival or a village");
    }

    @Test
    void aRefusedFailedOrSlowReadStoresNothingAndIsLogged() {
        blocks.refuse = "block_log_unavailable";
        talk.want(resident(CAME));
        run();
        assertEquals("Village building: outcome=refused code=block_log_unavailable players=0 stored=0 village=v1 "
                + "character=" + CHARACTER, log.getLast());

        blocks.refuse = null;
        clock.now = NOON.plus(Duration.ofMinutes(10));
        talk.want(resident(CAME));
        run();
        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.FAILED, "block_log_failed", List.of());
        talk.sweep();
        assertTrue(log.getLast().startsWith("Village building: outcome=failed code=block_log_failed"));

        clock.now = NOON.plus(Duration.ofMinutes(20));
        talk.want(resident(CAME));
        run();
        blocks.answer = new BlockActivityPort.Read(BlockActivityPort.State.READING, "reading", List.of());
        talk.sweep();
        assertEquals(2, log.size(), "still reading is not an end");
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        talk.sweep();
        assertTrue(log.getLast().startsWith("Village building: outcome=lost code=read_too_slow"));
        assertEquals(List.of(), memory.lines);
        assertEquals(Map.of(), memory.cursors);
    }

    private void run() {
        while (!dispatched.isEmpty()) {
            dispatched.removeFirst().run();
        }
    }

    private static VillagerMindContext resident(Instant came) {
        return resident(Optional.of(came));
    }

    private static VillagerMindContext resident(Optional<Instant> came) {
        return new VillagerMindContext(ACTOR, CHARACTER, "Aaron", "weaver", "male", "v1", "DAY", Optional.empty(),
                ApiOutcome.NOT_FOUND, "missing", "Weaver", List.of(), VillagerMindContext.Wishlist.NOT_READ, came, ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
    }

    private static BlockActivityPort.Work work(UUID player, int placed, int broken, String block, double x, double y,
                                               double z, Instant last) {
        return new BlockActivityPort.Work(player, placed, broken, List.of(block), x, y, z, last.minusSeconds(60), last);
    }

    private static final class Blocks implements BlockActivityPort {
        final List<String> started = new ArrayList<>();
        final UUID id = new UUID(7, 7);
        String refuse;
        Read answer = new Read(State.READING, "reading", List.of());

        @Override
        public Started start(UUID worldId, double x, double y, double z, int radiusBlocks, Duration since,
                             int maximumPlayers) {
            started.add("start " + x + "," + y + "," + z + " r" + radiusBlocks + " since " + since + " max"
                    + maximumPlayers);
            return refuse == null ? new Started(Optional.of(id), "accepted") : new Started(Optional.empty(), refuse);
        }

        @Override
        public Optional<Read> read(UUID readId) {
            return readId.equals(id) ? Optional.of(answer) : Optional.empty();
        }
    }

    private static final class Memory implements ObservedMemoryPort {
        final List<String> lines = new ArrayList<>();
        final List<ActorMemorySource> sources = new ArrayList<>();
        final Map<String, IngestionCursor> cursors = new HashMap<>();

        @Override
        public CompletableFuture<MemoryWriteResult> rememberObserved(UUID actorId, UUID characterId,
                ActorMemorySource source, String summary, Optional<UUID> aboutPlayer, Optional<String> topic) {
            lines.add(summary + "|" + aboutPlayer.orElseThrow() + "|" + topic.orElseThrow());
            sources.add(source);
            return CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        }

        @Override
        public CompletableFuture<MemoryWriteResult> rememberDeal(ai.epic.minds.memory.PlayerDealRecord deal) {
            var fact = deal.asMemory();
            return rememberObserved(deal.actorId(), deal.memoryIdentity(), fact.source(), fact.summary(),
                    fact.counterpart(), fact.topic());
        }

        @Override
        public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId) {
            return CompletableFuture.completedFuture(Optional.ofNullable(cursors.get(consumerId)));
        }

        @Override
        public CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor) {
            cursors.put(consumerId, cursor);
            return CompletableFuture.completedFuture(null);
        }
    }

    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
