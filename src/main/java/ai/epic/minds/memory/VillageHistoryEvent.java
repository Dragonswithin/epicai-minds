package ai.epic.minds.memory;

import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.Objects;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** A confirmed village publication, retained by Minds independently of prose-memory pruning.
 * Details are explicit, versioned JSON built from public immutable facts by the owner adapter;
 * no Java-object serialization, player account identity, prompt or current-roster reconstruction.
 */
public record VillageHistoryEvent(UUID sourceId, UUID eventId, UUID worldId, long sequence,
                                 String villageKey, String kind, Instant occurredAt, String details,
                                 boolean projectionKnown, Optional<Projection> memory) {
    public VillageHistoryEvent {
        Objects.requireNonNull(sourceId, "sourceId");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(memory, "memory");
        if (sequence < 1 || villageKey == null || villageKey.isBlank() || villageKey.length() > 256
                || kind == null || !java.util.Set.of("ALARM_RAISED", "ALARM_ENDED", "FEATURE_ADDED", "FEATURE_LOST",
                        "NAMED", "VISITOR_ARRIVED", "VISITOR_LEFT", "HOSTILE_KILLED").contains(kind) || details == null || details.length() > 131072
                || !JsonParser.parseString(details).isJsonObject()
                || (!projectionKnown && memory.isPresent())) {
            throw new IllegalArgumentException("Invalid confirmed village fact.");
        }
        if (memory.filter(value -> !value.kind().equals(kind) || value.witnesses().size() > 512).isPresent()) {
            throw new IllegalArgumentException("Village projection must retain exact publication provenance.");
        }
    }

    /** Only existing alarm/kill prose policy; other real publications remain history without new memories. */
    public record Projection(String kind, Optional<UUID> subject, Optional<String> subjectName,
                             Optional<String> cause, boolean raid, List<Member> witnesses) {
        public Projection {
            Objects.requireNonNull(subject, "subject");
            Objects.requireNonNull(subjectName, "subjectName");
            Objects.requireNonNull(cause, "cause");
            witnesses = List.copyOf(witnesses);
            if (!("ALARM_RAISED".equals(kind) || "ALARM_ENDED".equals(kind) || "HOSTILE_KILLED".equals(kind))
                    || ("HOSTILE_KILLED".equals(kind) != (subject.isPresent() && subjectName.isPresent() && cause.isPresent()))
                    || witnesses.size() > 512 || witnesses.stream().map(Member::characterId).distinct().count() != witnesses.size()) {
                throw new IllegalArgumentException("Invalid village-memory projection.");
            }
        }
    }

    /** Historical Core body attribution and character identity, never resolved from today's occupant. */
    public record Member(UUID actorId, UUID characterId) {
        public Member { Objects.requireNonNull(actorId, "actorId"); Objects.requireNonNull(characterId, "characterId"); }
    }

    public static String identity(UUID source, UUID event) { return "village/" + source + "/" + event; }
}
