package ai.epic.minds.runtime.ingest;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What happens in a village that its residents live through together, as the owner of village life
 * publishes it, carried without any Villagers type for {@link VillageEventMemories}.
 *
 * <p>Confirmed owner publications are projected by the resident/village replay adapters. Each happening
 * names the residents who were recorded in that village by the time it happened ({@link
 * Happening#witnesses}), so that nobody remembers what happened before it came. Happenings are
 * projected only after durable authoritative evidence is available.
 */
public interface VillageLifePort {
    /** What happened. */
    enum Kind {
        /** A resident died ({@link Happening#cause} says how, in Core's damage type). */
        DIED,
        /** A new resident came to live in a dead one's place ({@link Happening#predecessorName}). */
        REPLACED,
        /** The village's alarm rose: threats inside it, or a raid ({@link Happening#raid}). */
        ALARM_RAISED,
        /** The village's alarm ended. */
        ALARM_ENDED,
        /** A resident is starving with no food and has stopped its work to find some. */
        STARVING,
        /** A resident's food is down to the edge of starving: it does no work and waits at home. */
        AT_THE_EDGE,
        /** A resident that was starving or at the edge has eaten again. */
        FED,
        /**
         * A resident killed a hostile creature that came at the village (Villagers API 3.10); the
         * subject is the one who killed it and {@link Happening#cause} the creature's type key, such as
         * {@code minecraft:zombie}.
         */
        HOSTILE_KILLED
    }

    /**
     * A resident who lived in the village when it happened.
     *
     * @param actorId its Core actor id
     * @param characterId its character, under which its memories are kept
     */
    record Witness(UUID actorId, UUID characterId) {
        public Witness {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(characterId, "characterId");
        }
    }

    /**
     * One thing that happened in a village.
     *
     * @param id what makes it one happening, stable for the same event read twice
     * @param villageKey the village
     * @param subject the character it concerns, for a death, a replacement, a hunger or a kill
     * @param subjectName that character's name
     * @param predecessorName for a replacement, the name of the one it replaced
     * @param cause for a death, Core's damage type path, such as {@code mob_attack}; for a kill, the
     *     creature's type key, which it must have
     * @param raid for a raised alarm, whether a vanilla raid raised it
     * @param witnesses who lived there by then, never the one who died or the one who hungers
     */
    record Happening(String id, Kind kind, String villageKey, Optional<UUID> subject, Optional<String> subjectName,
                     Optional<String> predecessorName, Optional<String> cause, boolean raid, Instant at,
                     List<Witness> witnesses) {
        public Happening {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(villageKey, "villageKey");
            Objects.requireNonNull(subject, "subject");
            Objects.requireNonNull(subjectName, "subjectName");
            Objects.requireNonNull(predecessorName, "predecessorName");
            Objects.requireNonNull(cause, "cause");
            Objects.requireNonNull(at, "at");
            witnesses = List.copyOf(witnesses);
            boolean aboutSomebody = kind != Kind.ALARM_RAISED && kind != Kind.ALARM_ENDED;
            if (aboutSomebody != subjectName.isPresent() || (kind == Kind.REPLACED) != predecessorName.isPresent()) {
                throw new IllegalArgumentException("A death or a replacement names whom it concerns, and only those.");
            }
            if (kind == Kind.HOSTILE_KILLED && (subject.isEmpty() || cause.isEmpty())) {
                throw new IllegalArgumentException("A kill names who killed and what.");
            }
        }
    }

}
