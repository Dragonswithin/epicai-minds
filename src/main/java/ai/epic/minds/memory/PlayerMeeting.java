package ai.epic.minds.memory;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** UUID-only evidence of actual permitted dialogue publication, never an account name or raw transcript. */
public record PlayerMeeting(UUID publicationId, UUID actorId, UUID characterId, UUID playerId, Instant publishedAt) {
    /** Hidden recognition metadata, never dialogue content or gossip. */
    public static final String TOPIC = "met_player";

    public PlayerMeeting {
        Objects.requireNonNull(publicationId, "publicationId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(publishedAt, "publishedAt");
    }
}
