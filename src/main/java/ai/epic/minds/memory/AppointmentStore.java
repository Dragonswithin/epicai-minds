package ai.epic.minds.memory;

import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

/** Blocking intent journal. The lifecycle owner schedules every call on the existing storage worker. */
public interface AppointmentStore {
    int MAX_ATTEMPTS = 3;
    enum State { PENDING, SUBMITTING, ACCEPTED, EXHAUSTED, REVIEW, SUPERSEDED }
    record Pending(AppointmentAgreement agreement, int attempts) {
        public Pending {
            Objects.requireNonNull(agreement);
            if(attempts<0 || attempts>=MAX_ATTEMPTS) throw new IllegalArgumentException("Invalid appointment retry count.");
        }
    }
    /** Startup only, before any admission: a previous SUBMITTING outcome cannot be replayed. */
    void recover() throws SQLException;
    /** Bounded known-unsubmitted agreements still within their original time window, oldest first. */
    List<Pending> pending(Instant now,int limit,int offset) throws SQLException;
    /** Atomically reserves this exact attempt before any owner call. An unknown acknowledgement never permits submit. */
    Optional<AppointmentAuthority.Lease> begin(Pending expected) throws SQLException;
    /** An acknowledged reservation whose owner was never called may return to PENDING without using a refusal. */
    void release(Pending expected) throws SQLException;
    /** Exact known accepted request, known refusal, or unknown reply; no invented physical completion. */
    void resolve(Pending expected, State outcome, Optional<UUID> requestId) throws SQLException;
}
