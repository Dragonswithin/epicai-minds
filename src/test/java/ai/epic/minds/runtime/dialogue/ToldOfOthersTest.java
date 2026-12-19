package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks that what a character passes on says who it is about in words that cannot mean the
 * listener: a nameless player is "the traveller" in every stored memory of them, and
 * {@link ToldOfOthers} makes each other player one person, by the name they gave or by a place
 * in a count that starts after the listener. Covers a memory of a conversation and a memory made
 * from an event about the same player, two nameless players, a named one, a tale whose teller
 * was not kept, a listener that is a resident, and memories with nothing to reword. Pure values.
 */
final class ToldOfOthersTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final UUID TOM = UUID.fromString("6a4cf1b5-6c56-4c0b-93e8-3f8f6f3a1c11");
    private static final Instant NOON = Instant.parse("2026-11-11T12:00:00Z");
    private int next;

    @Test
    void eachNamelessPlayerIsOneOtherPersonAndNeverTheListener() {
        ActorMemoryEntry blow = deed(SAM, "A player attacked me. It happened twice.");
        ActorMemoryEntry refusal = told(SAM, "The traveller asked me to walk home, and I refused the traveller.", "danger");
        ActorMemoryEntry wool = told(ANA, "I sold wool to the traveller. The traveller's coin was good.", "trade");
        ActorMemoryEntry gate = told(TOM, "Tom told me the gate sticks.", "places");

        List<String> toAPlayer = ToldOfOthers.worded(List.of(blow, refusal, wool, gate), Map.of(), false).stream()
                .map(ActorMemoryEntry::summary).toList();

        assertEquals(List.of("Another traveller attacked me. It happened twice.",
                "Another traveller asked me to walk home, and I refused that traveller.",
                "I sold wool to a third traveller. That traveller's coin was good.",
                "Tom told me the gate sticks."), toAPlayer);
        assertEquals(List.of("A traveller attacked me. It happened twice.",
                        "A traveller asked me to walk home, and I refused that traveller.",
                        "I sold wool to a second traveller. That traveller's coin was good.", "Tom told me the gate sticks."),
                ToldOfOthers.worded(List.of(blow, refusal, wool, gate), Map.of(), true).stream()
                        .map(ActorMemoryEntry::summary).toList(), "to another resident nobody is counted from the listener");
        assertSame(gate, ToldOfOthers.worded(List.of(gate), Map.of(), false).getFirst(),
                "a memory that already names who it is about is left as it is");
    }

    @Test
    void aPlayerWhoGaveANameIsCalledByItEvenInMemoriesFromBeforeTheyGaveIt() {
        ActorMemoryEntry blow = deed(SAM, "I gave a player 3 emerald.");
        ActorMemoryEntry early = told(SAM, "The traveller asked after the well, and I sent the traveller north.", "places");
        ActorMemoryEntry other = told(ANA, "The traveller sells wool.", "trade");

        assertEquals(List.of("I gave Garrick 3 emerald.", "Garrick asked after the well, and I sent Garrick north.",
                "Another traveller sells wool."), ToldOfOthers.worded(List.of(blow, early, other), Map.of(SAM, "Garrick"), false)
                .stream().map(ActorMemoryEntry::summary).toList());
    }

    @Test
    void theTellerOfATaleWasNotKeptSoItIsNobodyInParticular() {
        ActorMemoryEntry tale = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), "The traveller says Hilda cheats at dice.", NOON,
                NameKey.id("Hilda"), Optional.of(ConversationRecollection.REPUTE), false, java.util.Optional.empty());
        ActorMemoryEntry blow = deed(SAM, "A player attacked me.");

        List<ActorMemoryEntry> worded = ToldOfOthers.worded(List.of(tale, blow), Map.of(), false);

        assertEquals("A traveller says Hilda cheats at dice.", worded.get(0).summary());
        assertEquals("Another traveller attacked me.", worded.get(1).summary(), "and the teller takes no place in the count");
        assertEquals(tale.counterpart(), worded.get(0).counterpart());
        assertEquals(tale.topic(), worded.get(0).topic());
    }

    /** A memory made from an event about this player, as ingestion stores it. */
    private ActorMemoryEntry deed(UUID player, String line) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), line, NOON, Optional.of(player), Optional.of("danger"), false, java.util.Optional.empty());
    }

    private ActorMemoryEntry told(UUID with, String text, String topic) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(with),
                Optional.of(topic), false, java.util.Optional.empty());
    }
}
