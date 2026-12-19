package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ConversationRecollection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Says, in each thing a character passes on, who it is about, so that it is never taken to be
 * about the one being answered.
 *
 * <p>A character knows a player only by the name that player gave it, so a
 * memory of a player who gave none calls them "the traveller", and a memory made from an event
 * calls its player {@link ActorMemoryEntry#UNNAMED_PLAYER}. To the one being answered, "the
 * traveller" in their own memories is themselves, which is right. In what the character knows
 * of <em>others</em> it is wrong twice over: every nameless player reads as the same person,
 * and that person reads as the one in front of the character. On the test server a resident struck by
 * one scripted player told two others, whom it had never met, "you struck me twice" and
 * refused them a favour.
 *
 * <p>{@link TurnMemories} therefore hands the hearsay it chose to {@link #worded} before a
 * prompt sees it. Each other player gets one way of being called for the whole prompt: the name
 * the character knows them by, or, having none, a place in a count that starts after the one
 * being answered ("another traveller", "a third traveller"), so two nameless players stay two
 * people. A memory made from an event takes those words for its player
 * ({@link WitnessedDeed#by}); a memory of a conversation has its "the traveller" replaced by
 * them. What was only heard said of somebody by name, stored under
 * {@link ConversationRecollection#REPUTE}, does not record who told it, so its teller becomes
 * "a traveller" and nobody in particular. A memory with no such words in it, as of another
 * resident, whom the text already names, is left as it is.
 *
 * <p>Nothing here decides what is passed on; this only words it. Pure and stateless.
 */
final class ToldOfOthers {
    /** What a memory of a conversation calls a player who gave no name, as the memory request is told to. */
    private static final Pattern THE_TRAVELLER = Pattern.compile("\\b[Tt]he traveller\\b");
    private static final List<String> AFTER_A_PLAYER = List.of("another traveller", "a third traveller",
            "a fourth traveller", "a fifth traveller");
    private static final List<String> TO_A_RESIDENT = List.of("a traveller", "a second traveller",
            "a third traveller", "a fourth traveller");

    private ToldOfOthers() {
    }

    /**
     * These memories of other people, each saying who it is about in words that cannot mean the
     * listener.
     *
     * @param hearsay what the character passes on, as stored, in the order to keep
     * @param names the name each other player gave the character, for those who gave one
     * @param toAResident whether the listener is another resident, who is no traveller to be
     *     counted from
     */
    static List<ActorMemoryEntry> worded(List<ActorMemoryEntry> hearsay, Map<UUID, String> names, boolean toAResident) {
        Objects.requireNonNull(names, "names");
        Map<UUID, String> nameless = new LinkedHashMap<>();
        List<ActorMemoryEntry> worded = new ArrayList<>(hearsay.size());
        for (ActorMemoryEntry memory : hearsay) {
            UUID about = memory.counterpart().orElseThrow();
            boolean deed = WitnessedDeed.is(memory);
            boolean repute = memory.topic().filter(ConversationRecollection.REPUTE::equals).isPresent();
            if (!deed && !THE_TRAVELLER.matcher(memory.summary()).find()) {
                worded.add(memory);
                continue;
            }
            String who;
            if (repute) {
                who = "a traveller"; // Who told it was not kept: nobody in particular, and so not the listener.
            } else if (names.get(about) != null && !names.get(about).isBlank()) {
                who = names.get(about);
            } else {
                who = nameless.computeIfAbsent(about, ignored -> counted(nameless.size(), toAResident));
            }
            worded.add(deed ? WitnessedDeed.by(memory, who) : memory.reading(retold(memory.summary(), who,
                    repute || nameless.containsKey(about))));
        }
        return worded;
    }

    private static String counted(int already, boolean toAResident) {
        List<String> words = toAResident ? TO_A_RESIDENT : AFTER_A_PLAYER;
        return already < words.size() ? words.get(already) : toAResident ? "one more traveller" : "yet another traveller";
    }

    /** The line with its first "the traveller" as {@code who} and any later one pointing back to them. */
    private static String retold(String line, String who, boolean nameless) {
        Matcher traveller = THE_TRAVELLER.matcher(line);
        StringBuilder retold = new StringBuilder();
        boolean first = true;
        while (traveller.find()) {
            String words = first || !nameless ? who : "that traveller";
            boolean opens = traveller.start() == 0 || line.substring(0, traveller.start()).matches(".*[.!?]\\s+");
            traveller.appendReplacement(retold, Matcher.quoteReplacement(
                    opens ? words.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + words.substring(1) : words));
            first = false;
        }
        traveller.appendTail(retold);
        String told = retold.toString();
        return told.length() > ActorMemoryEntry.MAX_SUMMARY_CHARACTERS ? line : told;
    }
}
