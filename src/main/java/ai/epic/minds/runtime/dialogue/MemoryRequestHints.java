package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What the request that remembers a conversation is told the character already holds, apart from
 * what a turn's prompt may show ({@link TurnMemories}): the memories of the player it is not to
 * write again ({@link #knownOf}), and what it thinks of the people it can name, by the id of the
 * name ({@link #thoughtOfNamed}), so that what a player says of one of them is weighed against it.
 * {@link TurnKnowledge} notes both on the session at each turn for {@link ConversationMemoryPrompt}.
 * Pure: reads only the memories it is given.
 */
public final class MemoryRequestHints {
    /** Most memories of a player a memory request is told the character already has. */
    static final int MAX_KNOWN = 16;
    /** Most people a memory request is told the character's view of. */
    static final int MAX_THOUGHT_OF = 16;

    private MemoryRequestHints() {
    }

    /** As {@link #knownOf(List, UUID, Optional)}, of a player who has given the character no name. */
    public static List<String> knownOf(List<ActorMemoryEntry> recalled, UUID player) {
        return knownOf(recalled, player, Optional.empty());
    }

    /**
     * What the character already remembers of this player, as the texts a memory request is told
     * not to write again: the newest {@link #MAX_KNOWN} among the recalled memories, which is more
     * than a prompt holds, since a talk can go over ground older than the prompt's few. Opinions
     * and names are left out; the request is given the current ones separately. What the player
     * did to the character is among them, in the words the request calls that player by, so that
     * a view of them can weigh a deed as well as their talk.
     *
     * @param knownAs the name this player gave the character, when they gave one
     */
    public static List<String> knownOf(List<ActorMemoryEntry> recalled, UUID player, Optional<String> knownAs) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(knownAs, "knownAs");
        return WitnessedDeed.gathered(recalled.stream()
                        .filter(memory -> memory.counterpart().filter(player::equals).isPresent())
                        .filter(memory -> memory.topic().filter(ConversationRecollection.OPINION::equals).isEmpty())
                        .filter(memory -> memory.topic().filter(TurnMemories.HIDDEN::contains).isEmpty())
                        .map(memory -> WitnessedDeed.whenRemembering(memory, knownAs)).toList())
                .stream().map(ActorMemoryEntry::summary).limit(MAX_KNOWN).toList();
    }

    /**
     * What the character thinks of the people it can name, by {@link NameKey#id} of the name: for a
     * player who gave it one, its own opinion of them, and for anyone, what it has been told of
     * them, whichever is newer. At most {@link #MAX_THOUGHT_OF}, the newest first.
     *
     * @param recalled the character's memories as storage returned them, newest first
     * @param names what {@link TurnMemories#select} found it knows people as
     */
    public static Map<UUID, String> thoughtOfNamed(List<ActorMemoryEntry> recalled, TurnMemories.Names names) {
        Map<UUID, String> thought = new LinkedHashMap<>();
        for (ActorMemoryEntry memory : recalled) {
            if (thought.size() == MAX_THOUGHT_OF || memory.counterpart().isEmpty()) {
                continue;
            }
            UUID with = memory.counterpart().orElseThrow();
            if (memory.topic().filter(ConversationRecollection.REPUTE::equals).isPresent()) {
                thought.putIfAbsent(with, memory.summary());
            } else if (memory.topic().filter(ConversationRecollection.OPINION::equals).isPresent()) {
                Optional.ofNullable(names.ofOthers().get(with)).flatMap(NameKey::id)
                        .ifPresent(id -> thought.putIfAbsent(id, memory.summary()));
            }
        }
        return Map.copyOf(thought);
    }
}
