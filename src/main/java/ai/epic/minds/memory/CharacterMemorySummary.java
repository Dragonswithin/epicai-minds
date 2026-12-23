package ai.epic.minds.memory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What one character's stored memory holds, counted and dated, with one page of its entries: the
 * answer of {@link JdbcMemorySummary} to an operator's question about a resident.
 *
 * <p>A memory of a talk is written by a model that is told to keep names and particulars exactly as
 * they were said, so its text can hold a player's own words. It is here only when the caller asked
 * for it; otherwise such an entry has its subject, its counterpart and its time, and no text. A line
 * that code wrote from an event, and the one word of a regard, always come with their text. It does
 * name counterparts by UUID, players among them.
 *
 * @param characterId the Villagers character whose memory this is
 * @param total every stored entry, of all kinds together
 * @param kinds how many entries of each kind; a kind without any reads 0
 * @param oldest when the oldest remembered thing happened; empty without entries
 * @param newest when the newest one happened
 * @param confidences how many entries were told in confidence
 * @param playersMet how many players have had a published reply from it
 * @param deals completed exchanges with players that are kept item by item, beside the entries
 * @param topics every subject with its entries, the most frequent first
 * @param counterparts how many players, residents and names the entries are of
 * @param mostOften the counterparts with most entries, at most {@link JdbcMemorySummary#MOST_COUNTERPARTS}
 * @param page the requested entries: those that outlive pruning first, then the newest
 */
public record CharacterMemorySummary(UUID characterId, int total, Map<Kind, Integer> kinds, Optional<Instant> oldest,
                                     Optional<Instant> newest, int confidences, int playersMet, int deals,
                                     List<Topic> topics, int counterparts, List<Counterpart> mostOften,
                                     List<Entry> page) {
    public CharacterMemorySummary {
        Objects.requireNonNull(characterId, "characterId");
        kinds = Map.copyOf(kinds);
        Objects.requireNonNull(oldest, "oldest");
        Objects.requireNonNull(newest, "newest");
        topics = List.copyOf(topics);
        mostOften = List.copyOf(mostOften);
        page = List.copyOf(page);
    }

    /** The kinds a character's memories are kept and bounded by, as the store separates them. */
    public enum Kind {
        /** What was said to the character or by it: a conversation's memories, opinions, names and regards. */
        TALK,
        /** What a player did to it or with it. */
        DEED,
        /** What its own body lived through, with no player in it. */
        LIFE
    }

    /**
     * One subject.
     *
     * @param topic the subject as one lowercase word; empty for entries stored without one
     * @param newest when the newest entry of this subject happened
     */
    public record Topic(Optional<String> topic, int entries, Instant newest) {
        public Topic {
            Objects.requireNonNull(topic, "topic");
            Objects.requireNonNull(newest, "newest");
        }
    }

    /** What a counterpart is, as far as the stored rows tell. */
    public enum Who {
        PLAYER, RESIDENT,
        /** A name the character has heard talk of, or somebody the rows no longer tell apart. */
        OTHER
    }

    /** Somebody the entries are of, with how many and when the newest happened. */
    public record Counterpart(UUID id, Who who, int entries, Instant newest) {
        public Counterpart {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(who, "who");
            Objects.requireNonNull(newest, "newest");
        }
    }

    /**
     * One remembered thing.
     *
     * @param lasting whether it is the newest name, opinion, acquaintance, regard or appointment of
     *     its counterpart, which newer entries never push out
     * @param with the player, resident or name it is of, when it is of one
     * @param confidential whether it was told in confidence
     * @param happenedAt when it happened
     * @param text the line; empty for what was said in a talk, unless its text was asked for
     */
    public record Entry(Kind kind, Optional<String> topic, boolean lasting, Optional<UUID> with, boolean confidential,
                        Instant happenedAt, Optional<String> text) {
        public Entry {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(topic, "topic");
            Objects.requireNonNull(with, "with");
            Objects.requireNonNull(happenedAt, "happenedAt");
            Objects.requireNonNull(text, "text");
        }
    }
}
