package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StateService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for {@link ActionSenses#read}: which carried items and which visible mobs become
 * arguments a resident's actions may use, with Core's reads mocked.
 *
 * <p>The fight-target test must match Villagers' own policy, which these checks restate rather
 * than call; if Villagers changes whom residents may be sent at, both must move together.
 */
final class ActionSensesTest {
    private final EpicAiCoreApi core = mock(EpicAiCoreApi.class);
    private final InventoryService inventories = mock(InventoryService.class);
    private final StateService states = mock(StateService.class);
    private final PerceptionService perception = mock(PerceptionService.class);
    private final InventorySnapshot inventory = mock(InventorySnapshot.class);
    private final PhysicalStateSnapshot physical = mock(PhysicalStateSnapshot.class);
    private final PerceptionSnapshot scene = mock(PerceptionSnapshot.class);
    private final UUID world = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();

    @BeforeEach
    void readableBody() {
        when(core.inventory()).thenReturn(inventories);
        when(core.state()).thenReturn(states);
        when(core.perception()).thenReturn(perception);
        when(inventories.snapshot(new ActorId(actor))).thenReturn(ApiResult.success(inventory));
        when(states.physical(new ActorId(actor))).thenReturn(ApiResult.success(physical));
        when(perception.scene(new ActorId(actor))).thenReturn(ApiResult.success(scene));
        when(physical.position()).thenReturn(at(0));
        when(inventory.aggregateCounts()).thenReturn(Map.of(new ItemKey("minecraft:bread"), 6));
        when(scene.entities()).thenReturn(List.of());
    }

    @Test
    void carriedItemsKeepTheirKeysAndCounts() {
        assertEquals(Map.of("minecraft:bread", 6), ActionSenses.read(core, actor).carried());
    }

    @Test
    void onlyMobsResidentsMayBeSentAtAreHostilesNearestFirst() {
        UUID zombie = UUID.randomUUID();
        UUID skeleton = UUID.randomUUID();
        when(scene.entities()).thenReturn(List.of(
                seen(zombie, "minecraft:zombie", 9, Optional.empty(), true, true, false),
                seen(skeleton, "minecraft:skeleton", 4, Optional.empty(), true, true, false),
                seen(UUID.randomUUID(), "minecraft:creeper", 2, Optional.empty(), true, true, false),
                seen(UUID.randomUUID(), "minecraft:cow", 2, Optional.empty(), true, false, false),
                seen(UUID.randomUUID(), "minecraft:player", 2, Optional.empty(), true, true, false),
                seen(UUID.randomUUID(), "minecraft:zombie", 2, Optional.of(ActorId.random()), true, true, false),
                seen(UUID.randomUUID(), "minecraft:zombie", 2, Optional.empty(), false, true, false),
                seen(UUID.randomUUID(), "minecraft:zombie", 2, Optional.empty(), true, true, true)));

        assertEquals(List.of(new ActionSenses.Hostile(skeleton, "minecraft:skeleton", 4.0),
                new ActionSenses.Hostile(zombie, "minecraft:zombie", 9.0)), ActionSenses.read(core, actor).hostiles());
    }

    @Test
    void aFailedReadLeavesItsPartEmpty() {
        when(inventories.snapshot(any())).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "busy", "Busy."));
        when(perception.scene(any())).thenThrow(new IllegalStateException("private"));

        assertEquals(ActionSenses.NOTHING, ActionSenses.read(core, actor));
    }

    private VisibleEntityFact seen(UUID id, String type, double blocksAway, Optional<ActorId> actorId, boolean living,
                                   boolean hostile, boolean spectator) {
        return new VisibleEntityFact(id, actorId, type, at(blocksAway), Optional.empty(),
                Map.of("living", String.valueOf(living), "hostile", String.valueOf(hostile)), spectator);
    }

    private WorldPosition at(double x) {
        return new WorldPosition(world, "minecraft:overworld", x, 64, 0, 0f, 0f);
    }
}
