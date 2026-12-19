package ai.epic.minds.runtime.music;

import ai.epic.minds.runtime.dialogue.HeardMusicPort;
import io.github.dragonswithin.navidromecraft.api.HeardMusic;
import io.github.dragonswithin.navidromecraft.api.NavidromeCraftApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;

/**
 * Reads nearby music through NavidromeCraft's public API so a resident can
 * discuss what a player is listening to.
 *
 * <p>NavidromeCraft is optional. Its service is resolved through Bukkit's services manager at each
 * call, on the server thread, and a missing service, an unknown world or any failure answers an
 * empty list: nobody hears music, and nothing else changes. This adapter only reads
 * {@link NavidromeCraftApi#musicAt}; it never plays, stops or changes anything. A piece of music's
 * owner is told to the caller as that player's id when the player is online, so that the caller can
 * say whose it is without a name; the owner's account name, the place it plays from and a song's
 * whole words are read from the API by nobody here. It is the one class that names NavidromeCraft's
 * types, and is first touched only while that plugin is enabled.
 */
public final class NavidromeMusic implements HeardMusicPort {
    private final Server server;

    public NavidromeMusic(Server server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public List<Tune> heardAt(UUID worldId, double x, double y, double z) {
        Objects.requireNonNull(worldId, "worldId");
        try {
            if (!server.isPrimaryThread()) {
                return List.of();
            }
            NavidromeCraftApi music = server.getServicesManager().load(NavidromeCraftApi.class);
            World world = server.getWorld(worldId);
            if (music == null || world == null) {
                return List.of();
            }
            List<Tune> tunes = new ArrayList<>();
            for (HeardMusic heard : music.musicAt(new Location(world, x, y, z))) {
                if (heard == null || heard.title() == null || heard.title().isBlank()) {
                    continue;
                }
                Player owner = heard.ownerName() == null ? null : server.getPlayerExact(heard.ownerName());
                tunes.add(new Tune(heard.source() == HeardMusic.Source.HEADPHONES, heard.title(), text(heard.artist()),
                        text(heard.genre()), Math.max(0, heard.year()), Math.max(0.0, Math.min(1.0, heard.loudness())),
                        heard.paused(), Math.max(0, heard.speakers()), Math.max(0L, heard.playingSeconds()),
                        text(heard.lyricLine()), Optional.ofNullable(owner).map(Player::getUniqueId)));
            }
            return tunes;
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
