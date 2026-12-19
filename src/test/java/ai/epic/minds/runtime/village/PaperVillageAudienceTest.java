package ai.epic.minds.runtime.village;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StateService;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of who may be shown a resident's talk with another resident: an online, living
 * player holding the talk permission, in the body's world and within hearing of it, and nobody
 * when the body cannot be read or the call is off the server thread. Paper and Core are mocks.
 */
final class PaperVillageAudienceTest {
    private final Server server = mock(Server.class);
    private final EpicAiCoreApi core = mock(EpicAiCoreApi.class);
    private final StateService states = mock(StateService.class);
    private final PhysicalStateSnapshot physical = mock(PhysicalStateSnapshot.class);
    private final World world = mock(World.class);
    private final UUID worldId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final Player near = player(3, true);
    private final Player far = player(40, true);
    private final Player unpermitted = player(2, false);
    private final UUID character = UUID.randomUUID();
    private final PaperVillageAudience audience = new PaperVillageAudience(server, core, 24.0);

    @BeforeEach
    void aBodyAtTheOrigin() {
        when(server.isPrimaryThread()).thenReturn(true);
        when(world.getUID()).thenReturn(worldId);
        when(core.state()).thenReturn(states);
        when(states.physical(new ActorId(actor))).thenReturn(ApiResult.success(physical));
        when(physical.position()).thenReturn(new WorldPosition(worldId, "minecraft:overworld", 0, 64, 0, 0, 0));
        org.mockito.Mockito.doReturn(List.of(near, far, unpermitted)).when(server).getOnlinePlayers();
    }

    @Test
    void onlyAPermittedLivingPlayerWithinHearingInTheSameWorldListens() {
        assertEquals(List.of(near.getUniqueId()), audience.listeners(actor));

        when(near.isDead()).thenReturn(true);
        assertTrue(audience.listeners(actor).isEmpty());
        when(near.isDead()).thenReturn(false);
        World elsewhere = mock(World.class);
        when(elsewhere.getUID()).thenReturn(UUID.randomUUID());
        when(near.getWorld()).thenReturn(elsewhere);
        assertTrue(audience.listeners(actor).isEmpty(), "the same coordinates in another world are not near");
    }

    @Test
    void aBodyThatCannotBeReadOrACallOffTheServerThreadHasNoListeners() {
        when(states.physical(new ActorId(actor))).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "unknown", "No actor"));
        assertTrue(audience.listeners(actor).isEmpty());
        when(states.physical(new ActorId(actor))).thenThrow(new IllegalStateException("private provider detail"));
        assertTrue(audience.listeners(actor).isEmpty());
        when(server.isPrimaryThread()).thenReturn(false);
        assertTrue(audience.listeners(actor).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new PaperVillageAudience(server, core, 0));
    }

    @Test
    void aResidentExchangeHasNoPrivateChatOrActionBarDelivery() {
        when(server.getPlayer(near.getUniqueId())).thenReturn(near);

        audience.tell(near.getUniqueId(), actor, character, "Greta to Tom: Morning, Tom.");
        audience.tell(UUID.randomUUID(), actor, character, "Greta to Tom: Morning, Tom.");
        verify(near, never()).sendMessage(any(Component.class));
        verify(near, never()).sendActionBar(any(Component.class));
        verify(far, never()).sendMessage(any(Component.class));

        when(server.isPrimaryThread()).thenReturn(false);
        audience.tell(near.getUniqueId(), actor, character, "Tom to Greta: Morning.");
        verify(near, never()).sendMessage(any(Component.class));
    }

    private Player player(double blocksAway, boolean permitted) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission("epicai.minds.talk")).thenReturn(permitted);
        when(player.getWorld()).thenReturn(world);
        when(player.getLocation()).thenReturn(new Location(world, blocksAway, 64, 0));
        return player;
    }
}
