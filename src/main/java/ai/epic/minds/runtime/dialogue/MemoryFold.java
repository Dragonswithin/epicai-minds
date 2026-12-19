package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Folds a resident's older memories of one player into what it knows of that person (roadmap item
 * 24: "memory consolidated over time into what a resident knows of a person").
 *
 * <p>A prompt holds at most six memories of the player it answers, and older ones return only when
 * the player's line shares their words. Once the character holds {@link #FOLD_AT} or more foldable
 * memories of a player older than the newest {@link #KEEP_NEWEST} that no fold covers yet,
 * {@link #due} names them, oldest last, at most {@link #MOST_FOLDED}, with the summary they fold
 * into so far. The memory request already made when that player's next talk ends is then given
 * them in its context ({@link #context}) and writes {@code known_of_them}, a few sentences of what the character
 * knows of the person from those alone; no request is made for a fold. The writer stores what
 * {@link #accepted} keeps under {@link ConversationRecollection#ACQUAINTANCE}, with the player as counterpart and the time
 * of the newest memory folded as provenance. Exact participating source identities, saved with
 * the accepted summary, alone determine what raw memories it may stand in for.
 *
 * <p>Only the player's own memories of talk fold: a confidence keeps its mark and is never folded,
 * and neither is a deed, an opinion, a name, a promise or anything {@link TurnMemories#HIDDEN}. The
 * same request still sees confidences by other routes (what the character already remembers of
 * the player, and the talk itself), so {@link #leaks} refuses a fold that carries one: the
 * confidences of the player are kept here, never sent, and a fold holding {@link #LEAK_WORDS} of
 * the words that are a confidence's own, found in no memory folded, is dropped whole.
 * The fold changes only what that player's own prompt shows ({@link TurnMemories} shows it in
 * place of the memories it {@link #covers}); it is never passed on, and talk of the player to
 * anyone else still comes from the memories themselves, under the gossip rule. Nothing is deleted.
 * Pure and immutable.
 *
 * @param folded the memories to fold, newest first
 * @param soFar the summary they fold into, if one was written before
 * @param through the source time of the newest memory folded
 * @param confidences what the player told the character in confidence, never sent with the fold
 * @param coveredSources bounded exact raw-source participation, including certified prior coverage still recalled
 */
public record MemoryFold(List<String> folded, Optional<String> soFar, Instant through, List<String> confidences, Set<UUID> coveredSources) {
    /** Foldable memories, beyond the newest kept as they are, that make a fold due. */
    static final int FOLD_AT = 12;
    /** The newest memories of the player never folded. */
    static final int KEEP_NEWEST = 6;
    /** Most memories one fold is given. */
    static final int MOST_FOLDED = 24;
    /** Words of a confidence's own that make a fold carry it. */
    static final int LEAK_WORDS = 2;
    private static final java.util.regex.Pattern WORD = java.util.regex.Pattern.compile("[\\p{L}\\p{Nd}]+");
    private static final Set<String> NOT_FOLDED = Set.of(ConversationRecollection.OPINION,
            ConversationRecollection.REPUTE, ConversationRecollection.NAME, ConversationRecollection.REGARD,
            ConversationRecollection.RESIDENT_REGARD, PaidTalkReceipt.TOPIC, ai.epic.minds.memory.ConversationMemory.PROMISE, ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED,
            ACQUAINTANCE);

    /** A fold of a player who told the character nothing in confidence. */
    public MemoryFold(List<String> folded, Optional<String> soFar, Instant through, Set<UUID> coveredSources) {
        this(folded, soFar, through, List.of(), coveredSources);
    }

    public MemoryFold {
        coveredSources = Set.copyOf(coveredSources);
        if (coveredSources.isEmpty() || coveredSources.size() > ActorMemoryEntry.MAX_FOLDED_SOURCES) {
            throw new IllegalArgumentException("A fold needs bounded exact source participation.");
        }
        folded = List.copyOf(folded);
        confidences = List.copyOf(confidences);
        Objects.requireNonNull(soFar, "soFar");
        Objects.requireNonNull(through, "through");
        if (folded.isEmpty()) {
            throw new IllegalArgumentException("A fold folds something.");
        }
    }

    /** The newest fold of this player among the recalled memories, if any. */
    static Optional<ActorMemoryEntry> newest(List<ActorMemoryEntry> recalled, UUID player) {
        return recalled.stream().filter(memory -> memory.topic().filter(ACQUAINTANCE::equals).isPresent()
                && memory.counterpart().filter(player::equals).isPresent()).findFirst();
    }

    /** Whether a memory may be folded: the player's own talk, not a confidence, a deed or a kind kept apart. */
    static boolean foldable(ActorMemoryEntry memory, UUID player) {
        return memory.counterpart().filter(player::equals).isPresent() && !memory.confidential()
                && memory.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT
                && memory.topic().filter(NOT_FOLDED::contains).isEmpty();
    }

    /** Whether this fold, as stored, stands in for a memory in the player's own prompt. */
    static boolean covers(ActorMemoryEntry fold, ActorMemoryEntry memory, UUID player) {
        return fold.counterpart().filter(player::equals).isPresent()
                && fold.topic().filter(ACQUAINTANCE::equals).isPresent() && foldable(memory, player)
                && fold.foldedSources().filter(ids -> ids.contains(memory.source().sourceId())).isPresent();
    }

    /**
     * The fold due for this player, if one is.
     *
     * @param recalled the character's memories as storage returned them, newest first
     */
    static Optional<MemoryFold> due(List<ActorMemoryEntry> recalled, UUID player) {
        Optional<ActorMemoryEntry> before = newest(recalled, player);
        List<ActorMemoryEntry> open = new ArrayList<>();
        for (ActorMemoryEntry memory : recalled) {
            if (foldable(memory, player) && before.filter(fold -> covers(fold, memory, player)).isEmpty()) {
                open.add(memory);
            }
        }
        if (open.size() < KEEP_NEWEST + FOLD_AT) {
            return Optional.empty();
        }
        List<ActorMemoryEntry> folding = open.subList(KEEP_NEWEST, Math.min(open.size(), KEEP_NEWEST + MOST_FOLDED));
        List<String> confidences = recalled.stream().filter(memory -> memory.confidential()
                && memory.counterpart().filter(player::equals).isPresent()).map(ActorMemoryEntry::summary).toList();
        // Only recalled raw facts still need suppression; older pruned facts remain in the summary.
        Set<UUID> coverage = new java.util.LinkedHashSet<>();
        folding.forEach(memory -> coverage.add(memory.source().sourceId()));
        for (ActorMemoryEntry memory : recalled) {
            if (coverage.size() >= ActorMemoryEntry.MAX_FOLDED_SOURCES) break;
            if (before.filter(previous -> covers(previous, memory, player)).isPresent()) {
                coverage.add(memory.source().sourceId());
            }
        }
        return Optional.of(new MemoryFold(folding.stream().map(ActorMemoryEntry::summary).toList(),
                before.map(ActorMemoryEntry::summary), folding.getFirst().source().occurredAt(), confidences, coverage));
    }

    /**
     * Whether a fold carries a confidence: it holds at least {@link #LEAK_WORDS} (or all, when fewer)
     * of the words of four letters or more that are one confidence's own, standing in no memory
     * folded and in no earlier summary.
     *
     * @param more confidences the same reply learned, besides those the fold was made with
     */
    boolean leaks(String fold, List<String> more) {
        Set<String> written = words(fold);
        Set<String> allowed = new java.util.HashSet<>();
        folded.forEach(item -> allowed.addAll(words(item)));
        soFar.ifPresent(summary -> allowed.addAll(words(summary)));
        List<String> secrets = new ArrayList<>(confidences);
        secrets.addAll(more);
        for (String secret : secrets) {
            Set<String> own = words(secret);
            own.removeAll(allowed);
            long carried = own.stream().filter(written::contains).count();
            if (!own.isEmpty() && carried >= Math.min(LEAK_WORDS, own.size())) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> words(String text) {
        Set<String> words = new java.util.HashSet<>();
        WORD.matcher(text.toLowerCase(java.util.Locale.ROOT)).results().map(match -> match.group())
                .filter(word -> word.length() >= 4).forEach(words::add);
        return words;
    }

    /** The fold as a memory request's context: {@code {"to_fold":[...],"known_of_them_so_far":"..."}}. */
    String context() {
        JsonObject context = new JsonObject();
        JsonArray items = new JsonArray();
        folded.forEach(items::add);
        context.add("to_fold", items);
        soFar.ifPresent(summary -> context.addProperty("known_of_them_so_far", summary));
        return context.toString();
    }

    /** What may be stored of a reply's {@code known_of_them}: one plain line within a memory's length. */
    static Optional<String> accepted(String written) {
        String line = Objects.requireNonNull(written, "written").strip();
        if (line.isEmpty() || line.length() > ActorMemoryEntry.MAX_SUMMARY_CHARACTERS
                || line.codePoints().anyMatch(value -> Character.isISOControl(value)
                || Character.getType(value) == Character.LINE_SEPARATOR
                || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)
                || ReplyGuard.violation(line, "").isPresent()) {
            return Optional.empty();
        }
        return Optional.of(line);
    }
}
