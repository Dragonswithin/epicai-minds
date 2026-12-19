package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What music can be heard at a place, from the speakers and headphones players bring.
 *
 * <p>the maintainer asked for villagers who have something to say about the music a player plays near them
 * (2026-11-11), and allowed this plugin to read the music plugin's API for that one purpose. This
 * Minds-owned port carries what a bystander would know of each piece of music without any type of
 * that plugin, of Core or of Paper. Its implementer is {@code NavidromeMusic}, present only while
 * NavidromeCraft is enabled; {@link MusicKnowledge} turns the answer into what one resident hears
 * and makes of it. Nothing here plays, stops or changes any music.
 *
 * <p>The port is asked on the server thread and must not block or load chunks. An implementer that
 * cannot answer returns an empty list rather than throwing.
 */
public interface HeardMusicPort {
    /**
     * One piece of music that can be heard at the place asked about.
     *
     * @param headphones whether it comes from a player's headphones, overheard, and not a speaker
     * @param title the song's title
     * @param artist its artist, blank when unknown
     * @param genre its genre as the music library has it, blank when unknown
     * @param year its release year, 0 when unknown
     * @param loudness how loud it is at that place, from 0 (cannot be heard) to 1 (a speaker at
     *     full volume close by)
     * @param paused whether it is stopped for now: it can be spoken of, but is not heard
     * @param speakers how many speakers play it together, 0 for headphones
     * @param playingSeconds how long it has played without a stop, across songs
     * @param lineBeingSung the words being sung now, blank when there are none
     * @param owner the player whose speaker or headphones it is, when that player is online; it
     *     says whose music this is and is never shown to a model
     */
    record Tune(boolean headphones, String title, String artist, String genre, int year, double loudness, boolean paused,
                int speakers, long playingSeconds, String lineBeingSung, Optional<UUID> owner) {
        public Tune {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(artist, "artist");
            Objects.requireNonNull(genre, "genre");
            Objects.requireNonNull(lineBeingSung, "lineBeingSung");
            Objects.requireNonNull(owner, "owner");
            if (title.isBlank() || !(loudness >= 0.0) || loudness > 1.0 || speakers < 0 || playingSeconds < 0) {
                throw new IllegalArgumentException("A tune has a title, a loudness from 0 to 1 and no negative counts.");
            }
        }
    }

    /** The music that can be heard at a spot, nearest first; empty where it is silent. */
    List<Tune> heardAt(UUID worldId, double x, double y, double z);
}
