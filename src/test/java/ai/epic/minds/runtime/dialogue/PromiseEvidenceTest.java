package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.PlayerDealRecord;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link PromiseEvidence}: which promises name goods to be handed over, and which completed
 * hand-overs back one reported kept.
 */
final class PromiseEvidenceTest {
    private static final Set<String> ITEMS = Set.of("acacia log", "oak log", "bread", "wheat", "bell", "oak planks",
            "oak fence", "iron ingot");
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final UUID PLAYER = new UUID(1, 3);
    private static final Instant MADE = Instant.parse("2026-12-07T17:51:00Z");

    @Test
    void goodsAreNamedAfterAHandOverVerbOrACountAndPlacesAreNot() {
        assertEquals(Set.of("acacia log"), PromiseEvidence.goodsNamed(
                "The traveller promised me a day's work to fetch acacia logs for the animal pen.", ITEMS));
        assertEquals(Set.of("log"), PromiseEvidence.goodsNamed("Sam promised to bring me some logs.", ITEMS));
        assertEquals(Set.of("bread"), PromiseEvidence.goodsNamed("I promised Sam three loaves.", ITEMS));
        assertEquals(Set.of("iron ingot"), PromiseEvidence.goodsNamed("Sam will pay me 2 iron ingots.", ITEMS));
        assertTrue(PromiseEvidence.goodsNamed("Sam promised to meet me at the bell at noon.", ITEMS).isEmpty());
        assertTrue(PromiseEvidence.goodsNamed("I promised to show Sam the way to the well.", ITEMS).isEmpty());
    }

    @Test
    void aPromiseOfGoodsIsBackedOnlyByAHandOverOfThemWithThatPlayerSinceItWasMade() {
        ActorMemoryEntry promise = entry("Sam promised to fetch acacia logs.", MADE, ConversationMemory.PROMISE, PLAYER);
        assertFalse(PromiseEvidence.backed(promise, List.of(), PLAYER, ITEMS), "no receipt");
        assertFalse(PromiseEvidence.backed(promise, List.of(entry("A player gave me 30 acacia log.",
                MADE.minusSeconds(5), PlayerDealRecord.TOPIC, PLAYER)), PLAYER, ITEMS), "before the promise");
        assertFalse(PromiseEvidence.backed(promise, List.of(entry("A player gave me 30 acacia log.",
                MADE.plusSeconds(5), PlayerDealRecord.TOPIC, new UUID(9, 9))), PLAYER, ITEMS), "another player");
        assertFalse(PromiseEvidence.backed(promise, List.of(entry("A player gave me 4 bread.",
                MADE.plusSeconds(5), PlayerDealRecord.TOPIC, PLAYER)), PLAYER, ITEMS), "other goods");
        assertFalse(PromiseEvidence.backed(promise, List.of(entry("Sam gave me 30 acacia log.",
                MADE.plusSeconds(5), ConversationMemory.PROMISE, PLAYER)), PLAYER, ITEMS), "a memory is no receipt");
        assertTrue(PromiseEvidence.backed(promise, List.of(entry(
                "A player gave me 30 acacia log. I received the gift through the gift window.",
                MADE.plusSeconds(25), PlayerDealRecord.TOPIC, PLAYER)), PLAYER, ITEMS));
    }

    @Test
    void aPromiseNamingNoGoodsIsSettledOnTheRecollectionsWord() {
        ActorMemoryEntry promise = entry("Sam promised to meet me at the bell at noon.", MADE, ConversationMemory.PROMISE,
                PLAYER);
        assertTrue(PromiseEvidence.backed(promise, List.of(), PLAYER, ITEMS));
    }

    private static ActorMemoryEntry entry(String summary, Instant at, String topic, UUID with) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.OBSERVED_EVENT, at), summary, at, Optional.of(with), Optional.of(topic), false,
                Optional.empty());
    }
}
