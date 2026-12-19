package ai.epic.minds.memory;

import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;

/**
 * Blocking persistence boundary for per-consumer {@link IngestionCursor} positions.
 *
 * <p>{@link DurableActorMemory} runs every call on its single storage worker, serialized with
 * memory writes, so a cursor saved after a batch's writes completed is never ahead of them.
 * Implementations share the memory pool and never close it. Failures propagate; a failed save
 * leaves the previous position, and the next replay re-presents already remembered events.
 */
public interface IngestionCursorStore {
    /** A source-confirmed limitation of private gift or merchant history. Neither goods nor a player is inferred. */
    enum Gap { SOURCE_REPLACED, RETAINED_HISTORY_GAP, PRIOR_HISTORY_UNKNOWN, WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED }

    /** Installs or verifies the cursor schema without changing memory tables. */
    void initializeSchema() throws SQLException;

    /** Returns the consumer's stored position, or empty when it has never saved one. */
    Optional<IngestionCursor> load(String consumerId) throws SQLException;

    /** Replaces the consumer's stored position in one transaction. */
    void save(String consumerId, IngestionCursor cursor) throws SQLException;

    /** Commits observed gap reasons and the source cursor together. Called only with nonempty gap evidence. */
    void saveWithGaps(String consumerId, IngestionCursor cursor, Set<Gap> gaps) throws SQLException;
}
