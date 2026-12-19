package ai.epic.minds.runtime.ingest;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Who changed blocks around a place, as EpicAI-Core reads it from the server's block log (Core API
 * 2.108, {@code WorldSurveyService.readBlockActivity}), carried without any Core type for
 * {@link VillageBuildingTalk}.
 *
 * <p>A read is started and then polled until it is done. Each player is named by their player id
 * and never by an account name, which no request of this plugin may hold. Rolled-back changes
 * and changes by the world or by entities are not counted. Server thread only; an implementer
 * that cannot answer says so in a code and never throws.
 */
public interface BlockActivityPort {
    /** Where one read stands. */
    enum State {
        /** The block log is still being read. */
        READING,
        /** The read is done and its players are known. */
        COMPLETE,
        /** It was not answered; the code says why. */
        FAILED
    }

    /**
     * One player's block changes inside a read area: totals only.
     *
     * @param playerId the player
     * @param placed blocks placed and not rolled back
     * @param broken blocks broken and not rolled back
     * @param blockKeys up to three namespaced block keys, commonest first
     * @param x mean x of the changes, in block coordinates
     * @param y mean y of the changes
     * @param z mean z of the changes
     * @param first when the earliest of the changes was made
     * @param last when the latest was made
     */
    record Work(UUID playerId, int placed, int broken, List<String> blockKeys, double x, double y, double z,
                Instant first, Instant last) {
        public Work {
            Objects.requireNonNull(playerId, "playerId");
            blockKeys = List.copyOf(blockKeys);
            Objects.requireNonNull(first, "first");
            Objects.requireNonNull(last, "last");
            if (placed < 0 || broken < 0 || placed + broken == 0 || last.isBefore(first)) {
                throw new IllegalArgumentException("Some blocks were changed, between two moments in order.");
            }
        }
    }

    /**
     * A read's answer so far.
     *
     * @param state reading, complete or failed
     * @param code a short machine-readable reason, such as {@code read} or a failure's cause
     * @param work the players who changed blocks there, most changes first; empty until complete
     */
    record Read(State state, String code, List<Work> work) {
        public Read {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(code, "code");
            work = List.copyOf(work);
        }
    }

    /**
     * The start of a read, or why there is none.
     *
     * @param readId the read to poll, when it started
     * @param code {@code accepted}, or the refusal's code
     */
    record Started(Optional<UUID> readId, String code) {
        public Started {
            Objects.requireNonNull(readId, "readId");
            Objects.requireNonNull(code, "code");
        }
    }

    /**
     * Starts a read of the block changes around a place.
     *
     * @param worldId the world the place is in
     * @param radiusBlocks the radius read around the place
     * @param since how far back to read
     * @param maximumPlayers the most players reported, the most active first
     */
    Started start(UUID worldId, double x, double y, double z, int radiusBlocks, Duration since, int maximumPlayers);

    /** The read so far, or empty when its owner no longer knows it. */
    Optional<Read> read(UUID readId);
}
