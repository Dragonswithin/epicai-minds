package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.minds.memory.ActorMemorySource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * How a memory of what a player did to a character reads to whoever it is told.
 *
 * <p>A memory made from an event, such as an attack or a trade, is stored with the player it is
 * about and calls that player {@link ActorMemoryEntry#UNNAMED_PLAYER}: the event happened before
 * anyone could say what the character knows them as, and a resident knows a player only by the
 * name that player gave it, which may come later, change, or never come.
 * {@link TurnMemories} therefore gives each such memory its words here, while it chooses the
 * memories of a turn, so the words are decided in code and by who is listening. The one who did
 * it is told of it as their own doing, whatever they call themselves, because the memory is kept
 * by the player and not by a name; {@link PlayerDialogueGrounding} lists those lines apart from
 * the rest of what the character remembers, so that it knows this very person by them. Anyone
 * else is told of it by the name the character knows that player by, or as the doing of another
 * traveller in words {@link ToldOfOthers} gives that cannot mean the listener, and the prompt
 * marks it as something that happened to the character at somebody else's hands. A
 * request that has a conversation remembered is given it in the words that request is told to
 * call the player.
 *
 * <p>Village talk ({@link ActorMemoryEntry#VILLAGE_TALK_TOPIC}, what folk in its village say a
 * player built there) is worded the same way, by who is listening, but it is not something the
 * character lived through: {@link #livedThrough} is false for it, so a prompt never sets it
 * among what has passed between the character and the doer, nor marks it as done to the
 * character; it is shown as what folk say.
 *
 * <p>The same deed done several times is several memories, one for each stretch of time it
 * happened in. {@link #gathered} tells it once and says how often, so that a player who traded
 * every morning does not fill a prompt with one line said five times.
 *
 * <p>Nothing here decides whether a memory is told at all: that stays with {@link TurnMemories}.
 * A memory of what the body lived through that is about no player, and every memory of a
 * conversation, is returned as it is. This class is pure and stateless.
 */
final class WitnessedDeed {
    /** What a deed's doer is called, as the one who did it, in the prompt of a turn that answers that very player. */
    static final String THEY = "they";
    /** What that same player is called where the deed was done with or to them. */
    static final String THEM = "them";
    /** What a memory request is told to call a player who has given no name. */
    static final String THE_TRAVELLER = "the traveller";

    private WitnessedDeed() {
    }

    /**
     * These memories with every deed told once: of the deeds that are about the same one and read
     * the same, the first stays, saying how often it happened when that is more than once, and the
     * rest are left out. Memories that are not deeds stay as and where they were.
     *
     * @param memories memories already worded for their listener, in the order to keep
     */
    static List<ActorMemoryEntry> gathered(List<ActorMemoryEntry> memories) {
        Map<String, Integer> times = new HashMap<>();
        for (ActorMemoryEntry memory : memories) {
            if (is(memory)) {
                times.merge(key(memory), 1, Integer::sum);
            }
        }
        Set<String> told = new HashSet<>();
        List<ActorMemoryEntry> once = new ArrayList<>(memories.size());
        for (ActorMemoryEntry memory : memories) {
            if (!is(memory)) {
                once.add(memory);
            } else if (told.add(key(memory))) {
                int count = times.get(key(memory));
                String counted = memory.summary() + " It happened " + (count == 2 ? "twice" : count + " times") + ".";
                once.add(count == 1 || counted.length() > ActorMemoryEntry.MAX_SUMMARY_CHARACTERS
                        ? memory : memory.reading(counted));
            }
        }
        return once;
    }

    private static String key(ActorMemoryEntry memory) {
        return memory.counterpart().orElseThrow() + "\n" + memory.summary();
    }

    /** Whether this is a memory of something a player did, made from an event and stored with that player. */
    static boolean is(ActorMemoryEntry memory) {
        return memory.source().kind() == ActorMemorySource.Kind.OBSERVED_EVENT && memory.counterpart().isPresent();
    }

    /** Whether this deed is village talk: what folk say a player did, which the character did not see. */
    static boolean villageTalk(ActorMemoryEntry memory) {
        return is(memory) && memory.topic().filter(ActorMemoryEntry.VILLAGE_TALK_TOPIC::equals).isPresent();
    }

    /** Whether this deed is one the character lived through: seen, heard or done to it, not only talked of. */
    static boolean livedThrough(ActorMemoryEntry memory) {
        return is(memory) && !villageTalk(memory);
    }

    /**
     * The memory as the character holds it while it answers the player who did the deed: "They
     * attacked me.", "They bought 2 bread from me for 1 emerald." A prompt lists such lines apart,
     * as what has passed between the character and the one it is speaking with, so "they" can be
     * nobody else.
     */
    static ActorMemoryEntry toTheOneWhoDidIt(ActorMemoryEntry memory) {
        if (!is(memory)) {
            return memory;
        }
        ActorMemoryEntry named = PlayerDealRecord.tradeWording(memory).naming(THEY, THEM);
        // A stored line says "A player was ...": "they" takes "were".
        return named.summary().startsWith("They was ") ? named.reading("They were " + named.summary().substring(9))
                : named;
    }

    /**
     * The memory as the character would tell it to anybody but the one who did the deed.
     *
     * @param who what {@link ToldOfOthers} calls that player for this listener: the name they gave
     *     the character, or words that cannot mean the listener
     */
    static ActorMemoryEntry by(ActorMemoryEntry memory, String who) {
        Objects.requireNonNull(who, "who");
        return is(memory) ? PlayerDealRecord.tradeWording(memory).naming(who) : memory;
    }

    /**
     * The memory as a request that has a conversation with that player remembered is told it,
     * among what the character already remembers of them.
     *
     * @param knownAs the name that player gave the character, when they gave one
     */
    static ActorMemoryEntry whenRemembering(ActorMemoryEntry memory, Optional<String> knownAs) {
        Objects.requireNonNull(knownAs, "knownAs");
        return is(memory) ? PlayerDealRecord.tradeWording(memory).naming(knownAs.filter(name -> !name.isBlank()).orElse(THE_TRAVELLER)) : memory;
    }
}
