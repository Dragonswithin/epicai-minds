package ai.epic.minds.memory;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * How {@link DurableActorMemory}'s storage worker stands at this moment and how its latest database
 * work ended, for an operator or an AI tool.
 *
 * <p>It is what this process saw: reading it asks nothing of the database, so a database that was
 * lost or came back since the last operation reads as it did then. It names a failure by type and
 * SQLSTATE and holds no address, statement or stored value.
 *
 * @param pending operations admitted and not finished, the running one included
 * @param capacity the most that may be pending ({@code memory.max-pending-operations})
 * @param closed whether storage has stopped taking work
 * @param lastFailure the latest operation the database failed; empty when none has
 * @param lastSuccessAt when the latest operation succeeded; empty when none has
 */
public record MemoryStorageState(int pending, int capacity, boolean closed, Optional<Failure> lastFailure,
                                 Optional<Instant> lastSuccessAt) {
    public MemoryStorageState {
        Objects.requireNonNull(lastFailure, "lastFailure");
        Objects.requireNonNull(lastSuccessAt, "lastSuccessAt");
    }

    /**
     * How the latest failed operation ended.
     *
     * @param kind the failure's type with its SQLSTATE, such as {@code PSQLException, SQLSTATE 57P01}
     */
    public record Failure(String kind, Instant at) {
        public Failure {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(at, "at");
        }
    }

    /** Whether the latest operation that ended is the failed one, with none succeeding since. */
    public boolean failing() {
        return lastFailure.filter(failure -> lastSuccessAt.filter(success -> success.isAfter(failure.at())).isEmpty())
                .isPresent();
    }
}
