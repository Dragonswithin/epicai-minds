package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Who a character's recalled memories say people are, read once for the turn they were recalled
 * for: the first thing {@link TurnMemories#select} needs, since whom a memory is of, and whom a
 * view kept under a name is of, depend on it.
 *
 * <p>A character knows a player only by the name that player gave it, and a name is a memory
 * under the topic {@link ConversationRecollection#NAME}. {@link #of} reads those rows: the newest
 * name of the one being spoken with and up to {@link TurnMemories.Names#MAX_EARLIER} it gave
 * before, and the newest name of every other player it has one for. It also gathers the receipts
 * of what the one being spoken with paid to hear before ({@link PaidTalk#RECEIPT}), which like a
 * name are never shown as a memory.
 *
 * <p>{@link #askedAfter} says whom a line asks after by name: the people it knows by a name whose
 * key is among the line's words, and the keys themselves, under which what it has only been told
 * of somebody is kept. Storage is asked for the same keys when the turn's memories are recalled
 * ({@link NameKey#heardIn}), so what the character keeps of that person is among the recalled
 * memories however old it is; here the choice learns that it should come to mind first. Most
 * words of a line are nobody's name, and a word that happens to be somebody's is taken as asking
 * after them: what is then said of them is still only what the character's nature lets pass.
 *
 * <p>Pure and immutable; it reads nothing but the list it is given, newest first.
 *
 * @param names what the character knows people as
 * @param receipts the receipts of what the one being spoken with paid to hear before, newest
 *     first, at most {@link PaidTalk#MAX_RECEIPTS}
 */
record PeopleKnown(TurnMemories.Names names, List<ActorMemoryEntry> receipts) {
    PeopleKnown {
        Objects.requireNonNull(names, "names");
        receipts = List.copyOf(receipts);
    }

    /**
     * Reads what the character knows people as from its recalled memories.
     *
     * @param recalled the character's memories as storage returned them, newest first
     * @param speakingWith the player, or the other resident's character, it is speaking with
     */
    static PeopleKnown of(List<ActorMemoryEntry> recalled, UUID speakingWith) {
        Objects.requireNonNull(speakingWith, "speakingWith");
        Optional<String> knownAs = Optional.empty();
        List<String> earlier = new ArrayList<>();
        Map<UUID, String> ofOthers = new HashMap<>();
        List<ActorMemoryEntry> receipts = new ArrayList<>();
        for (ActorMemoryEntry memory : recalled) {
            if (memory.counterpart().isEmpty()) {
                continue;
            }
            UUID with = memory.counterpart().orElseThrow();
            if (memory.topic().filter(PaidTalkReceipt.TOPIC::equals).isPresent()) {
                if (with.equals(speakingWith) && receipts.size() < PaidTalk.MAX_RECEIPTS) {
                    receipts.add(memory);
                }
                continue;
            }
            if (memory.topic().filter(ConversationRecollection.NAME::equals).isEmpty()) {
                continue;
            }
            String name = memory.summary();
            if (!with.equals(speakingWith)) {
                ofOthers.putIfAbsent(with, name);
            } else if (knownAs.isEmpty()) {
                knownAs = Optional.of(name);
            } else if (earlier.size() < TurnMemories.Names.MAX_EARLIER && !name.equalsIgnoreCase(knownAs.orElseThrow())
                    && earlier.stream().noneMatch(name::equalsIgnoreCase)) {
                earlier.add(name);
            }
        }
        return new PeopleKnown(new TurnMemories.Names(knownAs, earlier, ofOthers), receipts);
    }

    /**
     * The ids under which what is said of the one being spoken with is kept: the keys of the names
     * that one gave, and of a name nobody had to give.
     *
     * @param knownName the name of one the character knows without being told, another resident
     */
    Set<UUID> goingBy(Optional<String> knownName) {
        Set<UUID> ids = new HashSet<>();
        names.ofThisOne().flatMap(NameKey::id).ifPresent(ids::add);
        names.earlier().forEach(name -> NameKey.id(name).ifPresent(ids::add));
        knownName.flatMap(NameKey::id).ifPresent(ids::add);
        return ids;
    }

    /**
     * Whom a line asks after by name: every other player the character knows by a name whose key
     * is among the line's words, and the keys of those words themselves, which are the
     * counterparts of what it has been told of whoever goes by them. Empty for a line that names
     * nobody it could know, and for no line.
     */
    Set<UUID> askedAfter(String said) {
        Set<UUID> heard = NameKey.heardIn(said, CharacterMemoryRepository.MAX_WITH);
        if (heard.isEmpty()) {
            return heard;
        }
        Set<UUID> asked = new HashSet<>(heard);
        names.ofOthers().forEach((who, name) -> NameKey.id(name).filter(heard::contains).ifPresent(key -> asked.add(who)));
        return asked;
    }
}
