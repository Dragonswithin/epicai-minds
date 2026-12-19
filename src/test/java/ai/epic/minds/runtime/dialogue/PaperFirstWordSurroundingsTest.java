package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.EpicAiCoreApi;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link PaperFirstWordSurroundings#lookedAt} against mocked Paper types: a
 * resident in front of a player within talking distance is looked at, as the scripted player of
 * 2026-11-14 stood, facing south and looking a little down at one a block and a half away; one off
 * to the side, out of reach or out of sight is not; and of two in view the one nearer the middle.
 */
final class PaperFirstWordSurroundingsTest {
    private final Server server = mock(Server.class);
    /** Held here: a {@link Location} keeps its world only weakly. */
    private final World world = mock(World.class);
    private final Player player = mock(Player.class);
    private final UUID playerId = new UUID(1, 1);
    private final PaperFirstWordSurroundings surroundings = new PaperFirstWordSurroundings(server,
            mock(EpicAiCoreApi.class), 4.0);

    @Test
    void aResidentInFrontWithinTalkingDistanceIsLookedAtAndOneAsideOrAwayIsNot() {
        standing(new Location(world, 0.5, 64, 0.5, 0, 20));
        Mannequin ahead = body(new Location(world, 0.5, 64, 2.0), true);
        Mannequin aside = body(new Location(world, 2.5, 64, 1.5), true);
        Mannequin far = body(new Location(world, 0.5, 64, 6.0), true);
        Mannequin hidden = body(new Location(world, 0.6, 64, 1.9), false);

        nearby(ahead, aside, far);
        assertEquals(Optional.of(ahead.getUniqueId()), surroundings.lookedAt(playerId));
        nearby(aside, far);
        assertEquals(Optional.empty(), surroundings.lookedAt(playerId));
        nearby(hidden);
        assertEquals(Optional.empty(), surroundings.lookedAt(playerId));
        Mannequin almost = body(new Location(world, 0.9, 64, 2.0), true);
        nearby(almost, ahead);
        assertEquals(Optional.of(ahead.getUniqueId()), surroundings.lookedAt(playerId),
                "of two in view, the one nearer the middle");
        when(server.getPlayer(playerId)).thenReturn(null);
        assertEquals(Optional.empty(), surroundings.lookedAt(playerId));
    }

    @Test
    void theSpeaksFirstScenariosGeometryIsSeenAndWhatDropsItIsNot() {
        Mannequin ivy = body(new Location(world, 0.5, 64, 0.5), true);
        nearby(ivy);
        // Put on the resident, facing south (yaw 0) and looking down 20 degrees, then a step and a half back.
        for (double back : new double[] {1.2, 1.5}) {
            standing(new Location(world, 0.5, 64, 0.5 - back, 0, 20));
            assertEquals(Optional.of(ivy.getUniqueId()), surroundings.lookedAt(playerId), "stepped back " + back);
        }
        standing(new Location(world, 0.5, 64, -1.5, 0, 0));
        assertEquals(Optional.of(ivy.getUniqueId()), surroundings.lookedAt(playerId), "a level look at her face");
        // What leaves no line at all: still standing in her, or she has moved a block aside.
        standing(new Location(world, 0.5, 64, 0.5, 0, 20));
        assertEquals(Optional.empty(), surroundings.lookedAt(playerId), "a player standing in the resident sees no one");
        standing(new Location(world, 0.5, 64, -1.0, 0, 20));
        Mannequin aside = body(new Location(world, 1.5, 64, 0.5), true);
        nearby(aside);
        assertEquals(Optional.empty(), surroundings.lookedAt(playerId), "a block aside at a block and a half");
    }

    private void standing(Location feet) {
        when(server.getPlayer(playerId)).thenReturn(player);
        when(player.isOnline()).thenReturn(true);
        when(player.getLocation()).thenReturn(feet);
        when(player.getEyeLocation()).thenReturn(feet.clone().add(0, 1.62, 0));
    }

    private void nearby(Entity... bodies) {
        when(player.getNearbyEntities(anyDouble(), anyDouble(), anyDouble())).thenReturn(List.of(bodies));
    }

    private Mannequin body(Location at, boolean inSight) {
        Mannequin body = mock(Mannequin.class);
        UUID id = UUID.randomUUID();
        when(body.getUniqueId()).thenReturn(id);
        when(body.getLocation()).thenReturn(at);
        when(body.getHeight()).thenReturn(1.8);
        when(player.hasLineOfSight(body)).thenReturn(inSight);
        return body;
    }
}
