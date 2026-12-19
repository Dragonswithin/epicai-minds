package ai.epic.minds.memory;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable, bounded summary attributed to a character incarnation in a Core actor slot.
 *
 * <p>{@code actorId} records historical Core actor provenance, never a replaceable Bukkit entity
 * UUID. Durable recall can return this entry after the same character acquires a different actor.
 * {@code memoryIdentity} is a separate caller-supplied character incarnation UUID: a replacement
 * character may reuse an actor slot but must not inherit the previous character's memory.
 * {@code committedAt} is the caller-assigned record timestamp, not the database commit instant;
 * durable ordering comes from the repository's serialized commit sequence. Entries are for
 * bounded evidence summaries, with no executable intent or model authority.
 * Callers must validate summaries before admission: this value checks shape only and does not
 * establish truth, redact personal information, or detect all transcript copies.
 *
 * <p>A memory of a conversation also says whose talk it came from ({@code counterpart}), what it
 * is about as one lowercase word ({@code topic}) and whether it was told in confidence
 * ({@code confidential}). Those three exist so a resident can decide what it repeats to somebody
 * else. The counterpart is whoever the character was talking with: a player, by the player's
 * UUID, or another resident, by that resident's character UUID. A memory of something the body
 * lived through carries a counterpart and a topic when its line is about a player, such as the one
 * who attacked it or traded with it, and is never a confidence; one about no player has no
 * counterpart and no topic, which is also how every entry written before these existed reads.
 * The stored column keeps its first name, {@code with_player}.
 *
 * <p>A line made from an event is written by code when the event happens, before anyone can say
 * what the character will come to know that player as. It therefore calls the player
 * {@link #UNNAMED_PLAYER}, and whoever reads the memory for somebody puts the right words in
 * that place with {@link #naming}: the stored line itself never holds a player's name.
 *
 * @param counterpart the player or resident character the remembered conversation was with, or
 *     the player a remembered event names
 * @param topic the memory's subject as one word of lowercase letters and underscores, when known
 * @param confidential whether the player asked for it to be kept, or it was plainly private
 * @param foldedSources exact participating source identities of a private acquaintance fold; empty Optional
 *     means unknown legacy coverage, never a time-based claim. This metadata enters no prompt.
 */
public record ActorMemoryEntry(
        UUID actorId,
        UUID memoryIdentity,
        ActorMemorySource source,
        String summary,
        Instant committedAt,
        Optional<UUID> counterpart,
        Optional<String> topic,
        boolean confidential,
        Optional<java.util.Set<UUID>> foldedSources
) {
    /** Maximum summary length in Java UTF-16 code units; oversized text is rejected, not cut. */
    public static final int MAX_SUMMARY_CHARACTERS = 320;
    /** Most exact participating source identities retained by one fold. */
    public static final int MAX_FOLDED_SOURCES = 128;
    /** Longest topic word, in characters. */
    public static final int MAX_TOPIC_CHARACTERS = 24;
    /** What a line made from an event calls the player it is stored with, until {@link #naming} says who. */
    public static final String UNNAMED_PLAYER = "a player";
    /**
     * The topic of a line the character holds as village talk about a player: what folk in its
     * village say was done there, which it neither saw nor had done to it. Stored with the player,
     * without a name, like a line made from an event; a reader shows it as what folk say.
     */
    public static final String VILLAGE_TALK_TOPIC = "village_talk";
    private static final Pattern TOPIC = Pattern.compile("[a-z_]{1," + MAX_TOPIC_CHARACTERS + "}");
    private static final Pattern UNNAMED = Pattern.compile("\\b[Aa] player\\b");

    /** A memory of no known player or subject that is not a confidence. */
    public ActorMemoryEntry(UUID actorId, UUID memoryIdentity, ActorMemorySource source, String summary,
                            Instant committedAt) {
        this(actorId, memoryIdentity, source, summary, committedAt, Optional.empty(), Optional.empty(), false, Optional.empty());
    }

    public ActorMemoryEntry {
        Objects.requireNonNull(counterpart, "counterpart");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(foldedSources, "foldedSources");
        foldedSources = foldedSources.map(java.util.Set::copyOf);
        if (foldedSources.isPresent() && (foldedSources.orElseThrow().isEmpty()
                || foldedSources.orElseThrow().size() > MAX_FOLDED_SOURCES
                || counterpart.isEmpty() || confidential
                || !topic.filter(ConversationRecollection.ACQUAINTANCE::equals).isPresent()
                || source.kind() != ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY)) {
            throw new IllegalArgumentException("Exact fold coverage belongs only to a bounded private acquaintance summary.");
        }
        if (topic.isPresent() && !TOPIC.matcher(topic.orElseThrow()).matches()) {
            throw new IllegalArgumentException("A memory topic is one word of lowercase letters and underscores.");
        }
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(committedAt, "committedAt");
        if (summary.length() > MAX_SUMMARY_CHARACTERS) {
            throw new IllegalArgumentException("Actor memory summary exceeds the character limit.");
        }
        if (summary.codePoints().anyMatch(value -> Character.isISOControl(value)
                || Character.getType(value) == Character.LINE_SEPARATOR
                || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("Actor memory summary must be a single plain-text line.");
        }
        summary = summary.strip();
        if (summary.isBlank()) {
            throw new IllegalArgumentException("Actor memory summary must not be blank.");
        }
    }

    /**
     * As {@link #naming(String, String)}, for words that read the same wherever they stand, such
     * as a name or "a stranger".
     */
    public ActorMemoryEntry naming(String who) {
        return naming(who, who);
    }

    /**
     * This memory with the first {@link #UNNAMED_PLAYER} of its line replaced: by {@code opening}
     * when that player opens the line, where they are the one who did something and the words
     * take a capital, and by {@code within} when they come later in it, where something was done
     * with or to them. The entry is returned as it is when its line holds no such words, when the
     * words to put there are blank, or when the line would then pass
     * {@link #MAX_SUMMARY_CHARACTERS}.
     *
     * @param opening what the reader is to call that player at the head of the line, such as a
     *     name or "they"; one line of plain text
     * @param within what it is to call them anywhere else in it, such as the same name or "them"
     */
    public ActorMemoryEntry naming(String opening, String within) {
        Objects.requireNonNull(opening, "opening");
        Objects.requireNonNull(within, "within");
        Matcher unnamed = UNNAMED.matcher(summary);
        if (!unnamed.find()) {
            return this;
        }
        String words = (unnamed.start() == 0 ? opening : within).strip();
        if (words.isEmpty()) {
            return this;
        }
        if (unnamed.start() == 0) {
            words = words.substring(0, 1).toUpperCase(Locale.ROOT) + words.substring(1);
        }
        String named = summary.substring(0, unnamed.start()) + words + summary.substring(unnamed.end());
        return named.length() > MAX_SUMMARY_CHARACTERS ? this : reading(named);
    }

    /**
     * This memory as a reader words it for a listener: the same source, counterpart, topic and
     * confidence with another line. Such a copy is for a prompt and is never stored.
     *
     * @param line the line to read instead, within the bounds every summary keeps
     */
    public ActorMemoryEntry reading(String line) {
        return new ActorMemoryEntry(actorId, memoryIdentity, source, line, committedAt, counterpart, topic, confidential, foldedSources);
    }
}
