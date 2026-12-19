package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The word checks that decide what of a model's recollection may be kept, shared by the reading
 * of a talk with a player ({@link ConversationMemoryPrompt}) and of a talk between two residents
 * ({@link ResidentExchangePrompt}). Each is a pure function over plain text; none asks a model.
 *
 * <p>A name a player gave ({@link #saidByPlayer}) is kept only when it has the shape of one, is
 * not the resident's own, and stands in one of the player's own lines straight after words that
 * introduce oneself, such as "I am", "my name is" or "call me". The second condition was added
 * after a live run in which a player who asked "What has Garrick been telling you?" was taken to
 * be Garrick: a name a player only mentions is somebody else's. The cues are English, as
 * {@link ConversationFarewell}'s are, so a name given some other way is simply not learned that
 * time. Whether it is the player's true name is nobody's concern; a false one is theirs to give.
 *
 * <p>A view of somebody talked about ({@link #acceptedViews}) is kept only when the name has a
 * {@link NameKey}, stands as a whole word in the teller's lines, is nobody's of the conversation,
 * and is in no memory of the same reply marked as told in confidence, nor in anything the teller
 * let slip as one: what was said in confidence shapes no view, since a view shows in how the
 * character treats people.
 *
 * <p>What the character told somebody about a third person is no memory of the one who heard it.
 * {@link #retells} finds a memory that says such a thing again, in words the hearer did not say,
 * also when the reply wraps it in something the hearer did: on the test server a resident paid for what it
 * knew of one player stored it twice over as a memory of the buyer. {@link #echoes}, the looser
 * check, finds what one resident took away of a confidence the other let slip, so that it keeps
 * its mark. {@link #claimsReceivedGoods} identifies direct past-tense handover claims naming
 * a registry item in generated conversation memories and opinions. Physical gift memories have
 * their own receipt source. A memory is a recollection, not evidence: nothing here checks it against the world.
 */
final class RecollectionChecks {
    /** A name as a player might give it: letters, with spaces, apostrophes, hyphens or full stops between. */
    private static final Pattern NAME_SHAPE = Pattern.compile("\\p{L}[\\p{L}\\p{M}'\u2019. -]*");
    /** Most words in a name. */
    private static final int MAX_NAME_WORDS = 4;
    /** The words, in lower case, that a player's line has straight before a name they give as their own. */
    private static final Pattern INTRODUCES = Pattern.compile("(?:\\bi am|\\bi'm|\\bi\u2019m|\\bim|\\bname is|\\bname's"
            + "|\\bname\u2019s|\\bcall me|\\bcalls me|\\bcalled|\\bknown as|\\bknow me as|\\bgo by|\\bgoes by|\\bme as"
            + "|\\bthis is)(?: just| only| simply)?[ ,:]+$");
    /** Words of one thing passed on, not the player's own, that make a memory a retelling whatever else it says. */
    static final int RETOLD_WORDS = 4;
    /** Words too common to say what a memory is about, when one is compared with what was passed on. */
    private static final Set<String> SMALL_WORDS = Set.of("the", "and", "that", "this", "they", "them", "their", "theirs",
            "told", "said", "says", "asked", "about", "with", "from", "into", "for", "was", "were", "has", "had", "have",
            "his", "her", "him", "she", "its", "not", "but", "who", "what", "when", "where", "which", "there", "then",
            "you", "your", "one", "all", "any", "are", "traveller", "player");

    private static final Pattern RECEIVED_GOODS = Pattern.compile("\\b(?:(?:gave|gifted|handed|brought) (?:me|us)|"
            + "i (?:was given|received|picked up|accepted)) (?:the |their |some |those |these )?"
            + "(?:(?:" + StatedPrices.NUMBER + ") )?");
    private static final Pattern NEXT_WORD = Pattern.compile("[a-z]+");

    /** Checks the direct object of a handover so giving advice about a named item remains social speech. */
    static boolean claimsReceivedGoods(String words, Set<String> itemNames) {
        var line = words.toLowerCase(Locale.ROOT);
        var claim = RECEIVED_GOODS.matcher(line);
        while (claim.find()) {
            var word = NEXT_WORD.matcher(line);
            StringBuilder item = new StringBuilder();
            int start = claim.end();
            while (start < line.length() && word.region(start, line.length()).lookingAt()) {
                if (!item.isEmpty()) { item.append(' '); }
                item.append(word.group());
                String name = item.toString();
                if (itemNames.contains(name) || name.endsWith("s") && itemNames.contains(name.substring(0, name.length() - 1))
                        || itemNames.contains("bread") && (name.equals("loaf") || name.equals("loaves"))) {
                    return true;
                }
                start = word.end();
                if (start == line.length() || line.charAt(start) != ' ') { break; }
                start++;
            }
        }
        return false;
    }

    private RecollectionChecks() {
    }

    /**
     * Whether a memory says again something the character told the player about somebody else.
     * Of the memory's words that say what it is about, those the player never said in the
     * conversation are the character's own telling. The memory is a retelling when most of them,
     * and at least two, stand in one thing that was passed on; when {@value #RETOLD_WORDS} or more
     * of them do, however much else the sentence holds; or when most of them, and at least
     * three, stand in the things passed on taken together. The second and third were added after
     * a live run in which the reply wrapped the thing in the player's own doing, "The traveller
     * paid me two emeralds to hear what I knew of Orrin, and I told them he is new to Hollowmead
     * and keeps spare pickaxes under the flat stone at the river bend", which no single thing
     * covered by more than half. Such a memory is dropped whole, the true half with it: a reply is
     * thrown away, never mended. A memory made of the player's own words is never a retelling,
     * however like a piece of hearsay it reads.
     *
     * @param memory the recollection a reply wrote
     * @param said the player's lines in the conversation
     * @param passedOn what the conversation's prompts held of other people
     */
    static boolean retells(String memory, List<String> said, List<String> passedOn) {
        if (passedOn.isEmpty()) {
            return false;
        }
        Set<String> players = new HashSet<>();
        said.forEach(line -> players.addAll(words(line)));
        List<String> own = words(memory).stream().filter(word -> !holds(players, word)).toList();
        if (own.size() < 2) {
            return false;
        }
        Set<String> together = new HashSet<>();
        for (String told : passedOn) {
            Set<String> theirs = words(told);
            long shared = own.stream().filter(word -> holds(theirs, word)).count();
            if (shared >= RETOLD_WORDS || (shared >= 2 && shared * 5 >= own.size() * 3L)) {
                return true;
            }
            together.addAll(theirs);
        }
        long covered = own.stream().filter(word -> holds(together, word)).count();
        return covered >= 3 && covered * 5 >= own.size() * 3L;
    }

    /**
     * Whether a memory says some of what one of these things says: at least two of the words that
     * say what it is about stand in one of them. It is looser than {@link #retells} on purpose,
     * because it decides only that a memory is kept as a confidence: a wrong yes costs a discreet
     * character a piece of small talk, a wrong no lets a secret travel on without its mark.
     *
     * @param memory the recollection a reply wrote
     * @param told the things it may be saying again, each as it was worded for the request
     */
    static boolean echoes(String memory, List<String> told) {
        Set<String> own = words(memory);
        for (String thing : told) {
            Set<String> theirs = words(thing);
            if (own.stream().filter(word -> holds(theirs, word)).count() >= 2) {
                return true;
            }
        }
        return false;
    }

    /** The words of a text that say what it is about: three letters or more, in lower case. */
    private static Set<String> words(String text) {
        Set<String> words = new java.util.LinkedHashSet<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{Nd}]+")) {
            if (word.length() >= 3 && !SMALL_WORDS.contains(word)) {
                words.add(word);
            }
        }
        return words;
    }

    /** Whether these words hold this one, counting a word and its longer forms as one. */
    private static boolean holds(Set<String> words, String word) {
        for (String other : words) {
            String shorter = word.length() <= other.length() ? word : other;
            String longer = shorter == word ? other : word;
            if (word.equals(other) || (shorter.length() >= 4 && longer.startsWith(shorter))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The views that may be kept of what one speaker was told: each of a name with a
     * {@link NameKey} that the teller said as a whole word, that is nobody's of the conversation,
     * once for each person, in no memory marked as told in confidence, and not speaking as software.
     *
     * @param told the lines of the one who did the telling
     * @param notOthers the keys of those in the conversation, of whom it leaves no view; keys kept are added
     * @param memories the same reply's memories, whose confidences shape no view
     */
    static List<ConversationRecollection.View> acceptedViews(List<ConversationRecollection.View> views,
            List<String> told, Set<String> notOthers, List<ConversationMemory> memories) {
        return acceptedViews(views, told, notOthers, memories, List.of());
    }

    /**
     * As {@link #acceptedViews(List, List, Set, List)}, for a teller known to have been passing on
     * confidences: a view of anybody named in one of them is not kept either, whatever the reply's
     * own memories were marked.
     *
     * @param letSlip what the teller was passing on as told to it in confidence, as it was worded
     *     for the request
     */
    static List<ConversationRecollection.View> acceptedViews(List<ConversationRecollection.View> views,
            List<String> told, Set<String> notOthers, List<ConversationMemory> memories, List<String> letSlip) {
        List<ConversationRecollection.View> kept = new ArrayList<>();
        for (ConversationRecollection.View view : views) {
            Optional<String> key = NameKey.of(view.of());
            if (key.isEmpty() || !NAME_SHAPE.matcher(view.of()).matches() || !notOthers.add(key.orElseThrow())
                    || ReplyGuard.violation(view.opinion(), "").isPresent()
                    || told.stream().noneMatch(line -> holdsWord(line, key.orElseThrow()))
                    || memories.stream().anyMatch(memory -> memory.confidential()
                    && holdsWord(memory.text(), key.orElseThrow()))
                    || letSlip.stream().anyMatch(thing -> holdsWord(thing, key.orElseThrow()))) {
                continue;
            }
            kept.add(view);
        }
        return kept;
    }

    /** Whether a text holds this lower-case word as a whole word, whatever its case there. */
    private static boolean holdsWord(String text, String word) {
        String said = text.toLowerCase(Locale.ROOT);
        for (int at = said.indexOf(word); at >= 0; at = said.indexOf(word, at + 1)) {
            int after = at + word.length();
            if ((at == 0 || !Character.isLetterOrDigit(said.charAt(at - 1)))
                    && (after == said.length() || !Character.isLetterOrDigit(said.charAt(after)))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a name has the shape of one, is not the resident's, and stands in a player line as
     * whole words straight after words that introduce oneself.
     */
    static boolean saidByPlayer(String name, List<PublishedDialogue> turns, String residentName) {
        if (name.isEmpty() || !NAME_SHAPE.matcher(name).matches() || name.split(" +").length > MAX_NAME_WORDS
                || name.equalsIgnoreCase(residentName) || ReplyGuard.violation(name, "").isPresent()) {
            return false;
        }
        String wanted = name.toLowerCase(Locale.ROOT);
        for (PublishedDialogue turn : turns) {
            String said = turn.playerLine().toLowerCase(Locale.ROOT);
            for (int at = said.indexOf(wanted); at >= 0; at = said.indexOf(wanted, at + 1)) {
                int after = at + wanted.length();
                if ((at == 0 || !Character.isLetterOrDigit(said.charAt(at - 1)))
                        && (after == said.length() || !Character.isLetterOrDigit(said.charAt(after)))
                        && INTRODUCES.matcher(said.substring(0, at)).find()) {
                    return true;
                }
            }
        }
        return false;
    }
}
