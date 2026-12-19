package ai.epic.minds.memory;

import java.util.Objects;
import java.util.UUID;

/**
 * Durable position of the last external event one ingestion consumer has fully remembered.
 *
 * <p>The memory package stays independent of Core types: the runtime ingestion owner maps
 * Core's publishing-run cursor or Villagers' persistent resident-journal source to this value.
 * Sequences are scoped to that source; a resident journal survives process restart, and no
 * ordering across different source identities is implied.
 *
 * @param runId identity of the publishing run or persistent journal source
 * @param sequence the event's sequence within that run, at least 0
 */
public record IngestionCursor(UUID runId, long sequence) {
    public IngestionCursor {
        Objects.requireNonNull(runId, "runId");
        if (sequence < 0) {
            throw new IllegalArgumentException("Ingestion cursor sequence must not be negative.");
        }
    }
}
