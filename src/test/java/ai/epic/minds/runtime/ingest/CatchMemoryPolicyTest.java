package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link CatchMemoryPolicy}: only a completed world action is read back, only a fishing that
 * gained something is a catch, a fish is "caught" and anything else "fished up" in plain words, and
 * the same catch by the same character within the hour has the same source. Pure; no Core runs.
 */
final class CatchMemoryPolicyTest {
    private static final Instant NOON = Instant.parse("2026-11-15T12:00:00Z");
    private final ActorId actor = ActorId.random();

    @Test
    void aCompletedWorldActionIsReadBackAndAFailedOneIsNot() {
        WorldActionRequestId request = new WorldActionRequestId(UUID.randomUUID());
        assertEquals(Optional.of(request), CatchMemoryPolicy.completedWorldAction(event(request, true)));
        assertEquals(Optional.empty(), CatchMemoryPolicy.completedWorldAction(event(request, false)));
    }

    @Test
    void aFishIsCaughtAndAnythingElseIsFishedUpAndOnlyAFishingCounts() {
        assertEquals("I caught a tropical fish while fishing.", catchOf(Map.of("minecraft:tropical_fish", 1)).summary());
        assertEquals("I caught 2 salmon while fishing.", catchOf(Map.of("minecraft:salmon", 2)).summary());
        assertEquals("I fished up an enchanted book.", catchOf(Map.of("minecraft:enchanted_book", 1)).summary());
        assertEquals("I fished up a cod and a name tag.",
                catchOf(Map.of("minecraft:name_tag", 1, "minecraft:cod", 1)).summary());
        assertTrue(CatchMemoryPolicy.of(receipt(WorldActionKind.BREAK_BLOCK, Map.of("minecraft:dirt", 1))).isEmpty());
        assertTrue(CatchMemoryPolicy.of(receipt(WorldActionKind.FISH, Map.of("minecraft:fishing_rod", -1))).isEmpty(),
                "a rod lost and nothing gained is no catch");
    }

    @Test
    void theSameCatchWithinTheHourIsOneMemory() {
        UUID character = UUID.randomUUID();
        CatchMemoryPolicy.Catch cod = catchOf(Map.of("minecraft:cod", 1));
        assertEquals(cod.sourceId(character, NOON), cod.sourceId(character, NOON.plusSeconds(1_200)));
        assertNotEquals(cod.sourceId(character, NOON), cod.sourceId(character, NOON.plusSeconds(3_600)));
        assertNotEquals(cod.sourceId(character, NOON), catchOf(Map.of("minecraft:salmon", 1)).sourceId(character, NOON));
    }

    private CatchMemoryPolicy.Catch catchOf(Map<String, Integer> delta) {
        return CatchMemoryPolicy.of(receipt(WorldActionKind.FISH, delta)).orElseThrow();
    }

    private WorldActionReceipt receipt(WorldActionKind kind, Map<String, Integer> delta) {
        Map<ItemKey, Integer> keyed = new java.util.HashMap<>();
        delta.forEach((key, count) -> keyed.put(new ItemKey(key), count));
        return new WorldActionReceipt(new WorldActionRequestId(UUID.randomUUID()), actor, kind,
                new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 1, 64, 2, 0f, 0f), "minecraft:water",
                "minecraft:water", keyed, "epicai", NOON);
    }

    private CoreEvent event(WorldActionRequestId request, boolean completed) {
        return new CoreEvent(0, CoreEventKind.WORLD_ACTION, Optional.of(actor), Optional.of(request.value().toString()),
                completed ? "world_action_completed" : "world_action_failed_no_rod", 1, NOON,
                Optional.of(new CoreEventDetail.RequestEnded(CoreEventDetail.RequestFamily.WORLD_ACTION, completed,
                        completed ? Optional.empty() : Optional.of("no_rod"))), UUID.randomUUID());
    }
}
