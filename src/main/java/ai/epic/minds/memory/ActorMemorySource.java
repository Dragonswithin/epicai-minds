package ai.epic.minds.memory;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Identifies caller-supplied evidence for one actor memory summary.
 *
 * <p>The source UUID must identify an observed event, or be derived from a dialogue turn the
 * caller has already published: a conversation's memories each take an id made from the last
 * turn they cover and their place among them, so one turn can stand behind several memories.
 * A model request or an unpublished model response is not a publication source.
 * The kind records provenance; it does not prove that the summary's assertions are true.
 * Source text is deliberately absent. Occurrence time is supplied by the evidence owner.
 */
public record ActorMemorySource(UUID sourceId, Kind kind, Instant occurredAt) {
    public ActorMemorySource {
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(occurredAt, "occurredAt");
    }

    /** The two evidence categories admitted by the staging memory boundary. */
    public enum Kind {
        OBSERVED_EVENT,
        PUBLISHED_DIALOGUE_SUMMARY
    }
}
