package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.IngestionCursor;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Immutable confirmed resident history, projected by the versioned Villagers adapter on the server thread. */
public interface ResidentReplayPort {
    int PAGE_SIZE = 16;

    /** Explicit historic loss; never a fabricated resident transition or an unconfirmed event payload. */
    enum Gap { SOURCE_REPLACED, RETENTION_OR_WORLD_RESET, PRIOR_HISTORY_UNKNOWN,
        WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED }

    /**
     * One confirmed position. An ignored kind has knownMembers=true and no memory; uncertain
     * historical recipients have knownMembers=false and no memory, and cannot be skipped as empty.
     */
    record Entry(long sequence, UUID eventId, UUID worldId, boolean knownMembers, Optional<VillageLifePort.Happening> memory) {
        public Entry {
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(worldId, "worldId");
            memory = Objects.requireNonNull(memory, "memory");
            if (sequence < 1 || (!knownMembers && memory.isPresent())) {
                throw new IllegalArgumentException("Resident history needs stable event identity and certified recipients.");
            }
        }
    }

    /** Gap markers may occupy confirmed positions without inventing a memory-producing event. */
    record Page(UUID sourceId, List<Entry> entries, IngestionCursor next, long oldest, long head, Set<Gap> gaps) {
        public Page {
            Objects.requireNonNull(sourceId, "sourceId");
            entries = List.copyOf(entries);
            Objects.requireNonNull(next, "next");
            gaps = Set.copyOf(gaps);
            if (!sourceId.equals(next.runId()) || oldest < 1 || head < 0 || next.sequence() > head
                    || entries.size() > PAGE_SIZE) {
                throw new IllegalArgumentException("Invalid bounded resident replay page.");
            }
            long previous = 0;
            Set<UUID> seen = new HashSet<>();
            for (Entry entry : entries) {
                if (entry.sequence() <= previous || entry.sequence() > next.sequence() || !seen.add(entry.eventId())
                        || entry.memory().filter(happening -> !happening.id().equals(
                                "resident/" + sourceId + "/" + entry.eventId())).isPresent()) {
                    throw new IllegalArgumentException("Resident replay must be strictly ordered and uniquely identified.");
                }
                previous = entry.sequence();
            }
        }
    }

    /** Empty is UNAVAILABLE/unconfirmed, never an empty confirmed page. No world load or mutation. */
    Optional<Page> replay(Optional<IngestionCursor> after, int limit);
}
