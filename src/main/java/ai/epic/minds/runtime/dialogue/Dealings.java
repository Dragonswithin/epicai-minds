package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static ai.epic.minds.memory.ConversationMemory.PROMISE;
import static ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * What passes between a resident and one player beyond talk: promises, favours owed, and a need
 * it may ask them to meet (roadmap item 21). Every decision here is made in code from what is
 * stored or reported; a model only words it.
 *
 * <p>A promise is a memory the conversation memory request writes under the topic
 * {@link ConversationMemory#PROMISE}, in the words of the one who made it: "I promised Garrick two
 * loaves" for the resident's own, "Garrick promised to bring me three wheat" for the player's.
 * {@link #accepted} keeps one only when enough of its words stand in the lines of the side that
 * made it, the resident's replies for one that begins "I" and the player's lines otherwise, and,
 * for the resident's own, when it names no more of a thing than the turn's context said the
 * resident could part with ({@link ActionMenu#counts}), where it said. A memory request reads one
 * player's turns only, so a promise belongs to the player whose talk holds it, and another
 * player meets it only as talk of someone else, by the gossip rule in {@link TurnMemories}.
 *
 * <p>A promise stays open for {@link ConversationRecollection#PROMISE_OPEN_FOR} until a later memory request, shown it by id
 * ({@link #openInput}), reports it kept or dropped. That is stored by code as a {@link ConversationRecollection#PROMISE_SETTLED}
 * memory whose source id is made from the promise's own ({@link ConversationRecollection#settledPromiseSourceId}), so it is
 * matched to its promise by identity and never by a model's wording. {@link #openPromises} gives
 * the newest {@link #MOST_OPEN} still open.
 *
 * <p>{@link #block} is the turn's context entry. Where somebody else can hear the turn, a promise
 * made in confidence is held back as any confidence of the player's is ({@link TurnMemories#aloud}),
 * and a settled promise keeps its confidence mark when it is closed. A favour owed is read from the exchange memories
 * Core's events left in the last {@link #FAVOUR_WINDOW}, the newer deciding: the player gave the
 * resident something for nothing (not a payment for talk, which leaves a {@link PaidTalk#RECEIPT}
 * beside it), or the resident made the player a present. A favour is words and a gift only: it
 * never changes a price, which stays Villagers'. A resident may ask a player, on the first turn of
 * a talk, for the thing it needs most as Villagers' wishlist reports it, with the count it lacks,
 * but not a player who struck it, one its opinion marks as disliked, one with a promise still
 * open, after a first word of its own that was a warning or a reaction, or when the player's line
 * itself asks the resident to do something ({@link #asksSomething}): on the test server on 2026-11-14 a guard
 * asked to follow a player declined and asked for an iron ingot instead, and in evaluation every
 * reply to a request carried the ask, so help read as bought. Pure and stateless.
 */
final class Dealings {
    /** How long a freely given gift stays recent favour context; it never changes a price. */
    static final Duration FAVOUR_WINDOW = Duration.ofDays(7);
    /** Most open promises a prompt holds, and a memory request is shown. */
    static final int MOST_OPEN = ConversationRecollection.MAX_SETTLED;
    /** Words of a promise, beyond small ones and names, that must stand in its maker's lines. */
    static final int MATCH_WORDS = 2;
    private static final Duration PAYMENT_WINDOW = Duration.ofMinutes(5);
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{Nd}'’]+");
    private static final Set<String> SMALL = Set.of("promised", "promise", "promises", "said", "would", "will",
            "them", "they", "their", "they'd", "with", "that", "this", "from", "into", "some", "keep", "kept", "bring",
            "give", "back", "next", "time", "traveller", "agreed", "told", "have", "here", "there", "when", "then",
            "come", "comes", "once", "soon", "your", "yours");
    private static final Map<String, Integer> NUMBERS = Map.ofEntries(Map.entry("one", 1), Map.entry("two", 2),
            Map.entry("three", 3), Map.entry("four", 4), Map.entry("five", 5), Map.entry("six", 6),
            Map.entry("seven", 7), Map.entry("eight", 8), Map.entry("nine", 9), Map.entry("ten", 10),
            Map.entry("eleven", 11), Map.entry("twelve", 12), Map.entry("dozen", 12), Map.entry("fifteen", 15),
            Map.entry("twenty", 20), Map.entry("thirty", 30), Map.entry("forty", 40), Map.entry("fifty", 50),
            Map.entry("sixty", 60), Map.entry("stack", 64));
    /** Words after a count that may stand before the thing counted: "three loaves of bread". */
    private static final int THING_WITHIN = 4;
    private static final Pattern DISLIKED = Pattern.compile("\\b(?:rude|hostile|thief|thieving|liar|lying|cheat|"
            + "cheats|cheating|distrust|dislike|wary|threat|threatening|cruel|brute|dangerous|trouble|nasty|"
            + "scoundrel|villain|menace)\\b", Pattern.CASE_INSENSITIVE);
    /** Words a line begins with that ask the one spoken to to do something. */
    private static final Pattern BIDDING = Pattern.compile("^(?:please |now |hey |oi |so |then |ok |okay )?(?:follow|come|"
            + "wait|stay|go|walk|give|take|trade|sell|buy|fight|kill|help|show|lead|bring|defend|protect|guard|stop|"
            + "fetch|meet|keep|hold|carry|let's|lets)\\b");
    /** Words anywhere in a line that make it a request. */
    private static final Pattern ASKING = Pattern.compile("\\b(?:could you|can you|would you|will you|won't you|"
            + "please|i need you|help me|show me|take me|bring me|give me|sell me|lend me|walk me|lead me)\\b");
    /** {@code ExchangeMemoryPolicy}'s line for a gift to the resident, after naming. */
    private static final Pattern GAVE_ME = Pattern.compile("^.+ gave me .+\\.$");
    /** Its line for the resident's own gift to a player, after naming. */
    private static final Pattern GAVE_THEM = Pattern.compile("^.+ had .+ from me as a gift\\.$");

    private Dealings() {
    }

    /** The settling line, within a memory's length. */
    static String settledLine(String promise, boolean kept) {
        String line = promise.strip() + (kept ? " That promise was kept." : " That promise came to nothing.");
        return line.length() <= ActorMemoryEntry.MAX_SUMMARY_CHARACTERS ? line
                : line.substring(0, ActorMemoryEntry.MAX_SUMMARY_CHARACTERS);
    }

    /**
     * The resident's memories of gifts this player gave it ({@code "<name> gave me <goods>."}), any
     * age, so that a reply may thank for goods only when they were received ({@link ThanksForGoods}).
     */
    static List<String> receivedFrom(List<ActorMemoryEntry> recalled, UUID player) {
        return recalled.stream().filter(memory -> with(memory, player) && GAVE_ME.matcher(memory.summary()).matches())
                .map(ActorMemoryEntry::summary).toList();
    }

    /** This player's promises still open, newest first, at most {@link #MOST_OPEN}. */
    static List<ActorMemoryEntry> openPromises(List<ActorMemoryEntry> recalled, UUID player, Instant now) {
        Set<UUID> settled = new HashSet<>();
        for (ActorMemoryEntry memory : recalled) {
            if (topic(memory, PROMISE_SETTLED) && with(memory, player)) {
                settled.add(memory.source().sourceId());
            }
        }
        return recalled.stream().filter(memory -> topic(memory, PROMISE) && with(memory, player)
                        && !memory.committedAt().isBefore(now.minus(ConversationRecollection.PROMISE_OPEN_FOR))
                        && !settled.contains(ConversationRecollection.settledPromiseSourceId(memory.source().sourceId())))
                .limit(MOST_OPEN).toList();
    }

    /** The open promises as a memory request is shown them: each with the id a settling names it by. */
    static JsonArray openInput(List<ActorMemoryEntry> open) {
        JsonArray promises = new JsonArray();
        for (int index = 0; index < open.size() && index < MOST_OPEN; index++) {
            JsonObject promise = new JsonObject();
            promise.addProperty("promise", "p" + (index + 1));
            promise.addProperty("text", open.get(index).summary());
            promises.add(promise);
        }
        return promises;
    }

    /**
     * Whether a memory a request wrote may be kept as far as promises go: anything that is not a
     * promise, and a promise whose words stand in its maker's lines and, for the resident's own,
     * that names no more of a thing than it could part with.
     *
     * @param turns the turns of this player's talk the request read
     * @param names lower-case words of names, the player's and the resident's, which prove nothing
     * @param counts what the newest turn's context said the resident could part with, by the
     *     words it names each thing by; empty when it said nothing
     */
    static boolean accepted(ConversationMemory memory, List<PublishedDialogue> turns, Set<String> names,
                            Map<String, Integer> counts) {
        if (!PROMISE.equals(memory.topic())) {
            return true;
        }
        String text = memory.text().strip();
        boolean residents = text.startsWith("I ") || text.startsWith("I'") || text.startsWith("I’");
        StringBuilder lines = new StringBuilder();
        for (PublishedDialogue turn : turns) {
            lines.append(' ').append((residents ? turn.residentText() : turn.playerLine()).toLowerCase(Locale.ROOT));
        }
        if (!restates(lines.toString(), text, names)) {
            return false;
        }
        return !residents || withinCounts(words(text), counts);
    }

    /**
     * Whether a line says again the promise given: the words that say what the promise is about,
     * beyond small ones and names, at least {@link #MATCH_WORDS} of them, stand in the line.
     *
     * @param names lower-case words of names, which prove nothing
     */
    static boolean restates(String line, String promise, Set<String> names) {
        String said = line.toLowerCase(Locale.ROOT);
        List<String> content = content(promise, names);
        return !content.isEmpty()
                && content.stream().filter(word -> said.contains(stem(word))).count() >= Math.min(MATCH_WORDS,
                content.size());
    }

    /** The words of a text that say what it is about: four letters or more, not small, not a name. */
    private static List<String> content(String text, Set<String> names) {
        return words(text).stream().filter(word -> word.length() >= 4 && !SMALL.contains(word) && !names.contains(word))
                .distinct().toList();
    }

    /** Whether every count the promise names of a thing the context counted is within that count. */
    private static boolean withinCounts(List<String> words, Map<String, Integer> counts) {
        for (int index = 0; index < words.size(); index++) {
            Integer count = count(words.get(index));
            if (count == null) {
                continue;
            }
            for (int after = index + 1; after < words.size() && after <= index + THING_WITHIN; after++) {
                Optional<Integer> has = has(words.get(after), counts);
                if (has.isPresent()) {
                    if (count > has.orElseThrow()) {
                        return false;
                    }
                    break;
                }
            }
        }
        return true;
    }

    private static Integer count(String word) {
        if (!word.isEmpty() && word.length() <= 4 && word.chars().allMatch(Character::isDigit)) {
            return Integer.parseInt(word);
        }
        return NUMBERS.get(word);
    }

    /** How many the context said of the thing this word names, if it named it. */
    private static Optional<Integer> has(String word, Map<String, Integer> counts) {
        for (Map.Entry<String, Integer> thing : counts.entrySet()) {
            String head = thing.getKey().substring(thing.getKey().lastIndexOf(' ') + 1);
            if (word.equals(head) || (Math.min(word.length(), head.length()) >= 4
                    && stem(word).equals(stem(head)))) {
                return Optional.of(thing.getValue());
            }
        }
        return Optional.empty();
    }

    /** A word without the ending a plural or a tense may give it; "loaves" and "loaf" stay apart. */
    private static String stem(String word) {
        return word.length() <= 4 ? word : word.substring(0, Math.max(4, word.length() - 2));
    }

    private static List<String> words(String text) {
        return WORD.matcher(text.toLowerCase(Locale.ROOT)).results().map(match -> match.group()).toList();
    }

    /**
     * The turn's context entry of what passes between the resident and this player, or empty when
     * there is nothing to say.
     *
     * @param recalled the character's memories as storage returned them, newest first
     * @param opinion what the character thinks of this player, if anything
     * @param firstTurn whether this is the first turn of this player's talk
     * @param input the turn's input: a player's line, or a resident's own first word's direction
     */
    static Optional<JsonObject> block(List<ActorMemoryEntry> recalled, UUID player, Optional<String> opinion,
                                      VillagerMindContext.Wishlist wishlist, boolean firstTurn, String input,
                                      Instant now) {
        return block(recalled, player, opinion, wishlist, firstTurn, input, now, Optional.empty());
    }

    /**
     * As the seven-argument form, for a turn somebody else can hear when {@code overheardBy} holds
     * the character's nature: a promise made in confidence is then held back as
     * {@link TurnMemories#aloud} holds back any confidence of the player's.
     */
    static Optional<JsonObject> block(List<ActorMemoryEntry> recalled, UUID player, Optional<String> opinion,
                                      VillagerMindContext.Wishlist wishlist, boolean firstTurn, String input,
                                      Instant now, Optional<PersonaTraits> overheardBy) {
        JsonObject block = new JsonObject();
        List<ActorMemoryEntry> standing = openPromises(recalled, player, now);
        List<ActorMemoryEntry> open = overheardBy.map(nature -> TurnMemories.aloud(standing, nature)).orElse(standing);
        if (!open.isEmpty()) {
            JsonArray promises = new JsonArray();
            open.forEach(promise -> promises.add(promise.summary()));
            block.add("promises_between_you", promises);
        }
        favour(recalled, player, now).ifPresent(owed -> block.addProperty(owed, true));
        ResidentRelations.standing(recalled, player, false)
                .filter(regard -> regard == ConversationRecollection.Regard.LIKED
                        || regard == ConversationRecollection.Regard.FRIEND)
                .ifPresent(regard -> {
                    block.addProperty("you_like_this_player", true);
                    block.addProperty("optional_favour", "You may choose a kindness or ask for help. Past gifts and"
                            + " completed trades are history, not a debt. Every action, available item, price and"
                            + " consent still belongs to the current action menu and its owner.");
                });
        if (firstTurn && standing.isEmpty() && !reaction(input) && !asksSomething(input) && !struckBy(recalled, player)
                && opinion.filter(view -> DISLIKED.matcher(view).find()).isEmpty()) {
            need(wishlist).ifPresent(asked -> block.add("you_may_ask_them_for", asked));
        }
        return block.size() == 0 ? Optional.empty() : Optional.of(block);
    }

    /** Who owes whom a favour, by the newer of a gift each way in the time a favour lasts. */
    private static Optional<String> favour(List<ActorMemoryEntry> recalled, UUID player, Instant now) {
        for (ActorMemoryEntry memory : recalled) {
            if (memory.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT || !with(memory, player)
                    || memory.committedAt().isBefore(now.minus(FAVOUR_WINDOW))) {
                continue;
            }
            if (GAVE_ME.matcher(memory.summary()).matches() && !paidFor(recalled, player, memory.committedAt())) {
                return Optional.of("you_owe_them_a_favour");
            }
            if (GAVE_THEM.matcher(memory.summary()).matches()) {
                return Optional.of("they_owe_you_a_favour");
            }
        }
        return Optional.empty();
    }

    /** Whether what the player handed over then was a payment for talk, which leaves a receipt. */
    private static boolean paidFor(List<ActorMemoryEntry> recalled, UUID player, Instant when) {
        return recalled.stream().anyMatch(memory -> topic(memory, PaidTalkReceipt.TOPIC) && with(memory, player)
                && Duration.between(memory.committedAt(), when).abs().compareTo(PAYMENT_WINDOW) <= 0);
    }

    /** Whether this player ever struck the resident, as its body remembers it. */
    private static boolean struckBy(List<ActorMemoryEntry> recalled, UUID player) {
        return recalled.stream().anyMatch(memory -> memory.source().kind() == ActorMemorySource.Kind.OBSERVED_EVENT
                && with(memory, player) && topic(memory, CoreEventMemoryPolicy.ATTACK_TOPIC));
    }

    /** Whether a player's line asks the resident to do something, which is answered before any need of its own. */
    static boolean asksSomething(String input) {
        String line = input.strip().toLowerCase(Locale.ROOT).replace('\u2019', '\'');
        return BIDDING.matcher(line).find() || ASKING.matcher(line).find();
    }

    /** A first word of the resident's own that was not a greeting: a warning or a reaction. */
    private static boolean reaction(String input) {
        return input.startsWith("[") && !input.equals(FirstWords.CAME_UP);
    }

    /** The thing the resident needs most, as Villagers reports it, with how many it lacks. */
    private static Optional<JsonObject> need(VillagerMindContext.Wishlist wishlist) {
        if (wishlist.outcome() != ApiOutcome.SUCCESS) {
            return Optional.empty();
        }
        return wishlist.wishes().stream().filter(VillagerMindContext.Wish::need)
                .findFirst().map(wish -> {
                    JsonObject asked = new JsonObject();
                    asked.addProperty("thing", ActionMenu.words(wish.items().getFirst()));
                    asked.addProperty("count", wish.missing());
                    return asked;
                });
    }

    private static boolean with(ActorMemoryEntry memory, UUID player) {
        return memory.counterpart().filter(player::equals).isPresent();
    }

    private static boolean topic(ActorMemoryEntry memory, String topic) {
        return memory.topic().filter(topic::equals).isPresent();
    }
}
