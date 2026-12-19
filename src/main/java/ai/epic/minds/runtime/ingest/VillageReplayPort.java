package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.VillageHistoryEvent;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Confirmed owner publications, not Minds' long-term history. Captured only on the server thread. */
public interface VillageReplayPort {
    int PAGE_SIZE = 16;
    enum Gap { SOURCE_REPLACED, RETENTION_OR_WORLD_RESET, PRIOR_HISTORY_UNKNOWN,
        WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED }

    record Page(UUID sourceId, List<VillageHistoryEvent> events, IngestionCursor next,
                long oldest, long head, Set<Gap> gaps) {
        public Page {
            Objects.requireNonNull(sourceId, "sourceId");
            events = List.copyOf(events); gaps = Set.copyOf(gaps); Objects.requireNonNull(next, "next");
            if (!sourceId.equals(next.runId()) || oldest < 1 || head < 0 || next.sequence() > head
                    || events.size() > PAGE_SIZE) throw new IllegalArgumentException("Invalid village publication page.");
            long last = 0;
            var ids = new HashSet<UUID>();
            for (var event : events) {
                if (!event.sourceId().equals(sourceId) || event.sequence() <= last || event.sequence() > next.sequence()
                        || !ids.add(event.eventId())) throw new IllegalArgumentException("Invalid publication order/identity.");
                last = event.sequence();
            }
        }
    }

    /** Empty means unavailable/unconfirmed, never a confirmed empty page. */
    Optional<Page> replay(Optional<IngestionCursor> after, int limit);
}
