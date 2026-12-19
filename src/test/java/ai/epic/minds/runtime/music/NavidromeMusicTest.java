package ai.epic.minds.runtime.music;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.minds.runtime.dialogue.HeardMusicPort.Tune;
import io.github.dragonswithin.navidromecraft.api.HeardMusic;
import io.github.dragonswithin.navidromecraft.api.NavidromeCraftApi;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Offline checks that {@link NavidromeMusic} asks NavidromeCraft only for the music at a place,
 * carries over what a bystander would know, tells an owner by the id of an online player and never
 * by name, and answers nothing when the plugin, the world or the server thread is missing.
 * NavidromeCraft's API and Paper are mocked; no music plays.
 */
final class NavidromeMusicTest {
    private final Server server = mock(Server.class);
    private final ServicesManager services = mock(ServicesManager.class);
    private final NavidromeCraftApi api = mock(NavidromeCraftApi.class);
    private final World world = mock(World.class);
    private final UUID worldId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final NavidromeMusic music = new NavidromeMusic(server);

    @BeforeEach
    void aServerWithTheMusicPlugin() {
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getServicesManager()).thenReturn(services);
        when(services.load(NavidromeCraftApi.class)).thenReturn(api);
        when(server.getWorld(worldId)).thenReturn(world);
        Player owner = mock(Player.class);
        when(owner.getUniqueId()).thenReturn(ownerId);
        when(server.getPlayerExact("Lazy_architect")).thenReturn(owner);
    }

    @Test
    void theMusicAtAPlaceIsCarriedOverWithItsOwnerToldByIdAndNeverByName() {
        Location speaker = new Location(world, 12, 64, -6);
        when(api.musicAt(any())).thenReturn(List.of(
                new HeardMusic(HeardMusic.Source.SPEAKER, "Black Dog", "Led Zeppelin", "IV", "Rock", 1971, speaker,
                        "Lazy_architect", 2.5, false, "Hey, hey, mama", List.of("Hey, hey, mama", "said the way you move"),
                        80, 1.4, 3, 600),
                new HeardMusic(HeardMusic.Source.HEADPHONES, "The Parting Glass", null, "", null, 0, speaker, "Stranger",
                        1.0, true, null, List.of(), 90, -0.2, 0, -5)));

        List<Tune> heard = music.heardAt(worldId, 10, 64, -5);

        assertEquals(List.of(
                new Tune(false, "Black Dog", "Led Zeppelin", "Rock", 1971, 1.0, false, 3, 600, "Hey, hey, mama",
                        Optional.of(ownerId)),
                new Tune(true, "The Parting Glass", "", "", 0, 0.0, true, 0, 0, "", Optional.empty())), heard,
                "values out of range are brought into it, and an owner who is not online is nobody");
        ArgumentCaptor<Location> asked = ArgumentCaptor.forClass(Location.class);
        verify(api).musicAt(asked.capture());
        assertEquals(new Location(world, 10, 64, -5), asked.getValue());
        verify(api, never()).listeningTo(any());
    }

    @Test
    void withoutThePluginTheWorldOrTheServerThreadNothingIsHeard() {
        when(api.musicAt(any())).thenThrow(new IllegalStateException("private"));
        assertTrue(music.heardAt(worldId, 0, 64, 0).isEmpty(), "a failing plugin is silence");
        assertTrue(music.heardAt(UUID.randomUUID(), 0, 64, 0).isEmpty());
        when(services.load(NavidromeCraftApi.class)).thenReturn(null);
        assertTrue(music.heardAt(worldId, 0, 64, 0).isEmpty());
        when(server.isPrimaryThread()).thenReturn(false);
        assertTrue(music.heardAt(worldId, 0, 64, 0).isEmpty());
    }
}
