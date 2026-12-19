package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks what a character's recalled memories say people are: the names the one it speaks with
 * gave, the newest name of everybody else, the receipts of that one alone, the keys what is said
 * of that one is kept under, and whom a line asks after by name. Pure values; no storage, server
 * or model.
 */
final class PeopleKnownTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final UUID BOB = UUID.fromString("7b1f6d0e-98f4-4f0b-8f0a-2f5a6d1c9e33");
    private static final Instant NOON = Instant.parse("2026-11-13T12:00:00Z");
    private long next = 1;

    @Test
    void namesAreReadNewestFirstForTheOneSpokenWithAndForEverybodyElse() {
        List<ActorMemoryEntry> recalled = List.of(
                row(SAM, "Aldous", ConversationRecollection.NAME),
                row(ANA, "Ana of the mill", ConversationRecollection.NAME),
                row(SAM, "Sam keeps a horse.", "animals"),
                row(SAM, "Garrick", ConversationRecollection.NAME),
                row(SAM, "aldous", ConversationRecollection.NAME),
                row(SAM, "Sir Roderick", ConversationRecollection.NAME),
                row(SAM, "Wat", ConversationRecollection.NAME),
                row(ANA, "Anna", ConversationRecollection.NAME),
                row(BOB, "Sam told me he distrusts Bob.", "personal"));

        PeopleKnown known = PeopleKnown.of(recalled, SAM);

        assertEquals(Optional.of("Aldous"), known.names().ofThisOne());
        assertEquals(List.of("Garrick", "Sir Roderick"), known.names().earlier(),
                "the two before it, a repeat of the newest left out and no more than two");
        assertEquals(Map.of(ANA, "Ana of the mill"), known.names().ofOthers(), "the newest of each other one that gave a name");
        assertEquals(Set.of(NameKey.id("Aldous").orElseThrow(), NameKey.id("Garrick").orElseThrow(),
                        NameKey.id("Roderick").orElseThrow(), NameKey.id("Tom").orElseThrow()),
                known.goingBy(Optional.of("Tom")), "what is said of the one spoken with is kept under each name it goes by");
        assertEquals(TurnMemories.Names.NONE, PeopleKnown.of(List.of(row(SAM, "Sam keeps a horse.", "animals")), SAM).names());
    }

    @Test
    void onlyTheReceiptsOfTheOneSpokenWithAreGatheredAndNoMoreThanItsBound() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        recalled.add(row(ANA, "Garrick", PaidTalkReceipt.TOPIC));
        for (int index = 0; index < PaidTalk.MAX_RECEIPTS + 2; index++) {
            recalled.add(row(SAM, "Ana of the mill", PaidTalkReceipt.TOPIC));
        }

        PeopleKnown known = PeopleKnown.of(recalled, SAM);

        assertEquals(recalled.subList(1, 1 + PaidTalk.MAX_RECEIPTS), known.receipts());
        assertEquals(TurnMemories.Names.NONE, known.names(), "a receipt's line is not a name anybody gave");
    }

    @Test
    void aLineAsksAfterThoseItKnowsByANameAmongItsWordsAndAfterTheNamesThemselves() {
        PeopleKnown known = PeopleKnown.of(List.of(row(ANA, "Ana of the mill", ConversationRecollection.NAME),
                row(BOB, "Old Bob", ConversationRecollection.NAME), row(SAM, "Garrick", ConversationRecollection.NAME)), SAM);

        Set<UUID> asked = known.askedAfter("Is Ana's mill still grinding, and what of Hilda?");

        assertTrue(asked.contains(ANA), "the player it knows as Ana");
        assertTrue(asked.contains(NameKey.id("Hilda").orElseThrow()), "and what it has only been told of a Hilda");
        assertTrue(!asked.contains(BOB), "nobody the line does not name");
        assertTrue(known.askedAfter("").isEmpty());
        assertTrue(known.askedAfter("the a").isEmpty(), "a line of no possible names asks after nobody");
    }

    private ActorMemoryEntry row(UUID with, String text, String topic) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(7, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(with), Optional.of(topic),
                false, java.util.Optional.empty());
    }
}
