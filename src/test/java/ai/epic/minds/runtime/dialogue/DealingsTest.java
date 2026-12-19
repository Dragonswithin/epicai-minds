package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link Dealings}: which promises a memory request may keep and whose they are,
 * a resident's promise of more than it could part with refused, a settling matched to its promise
 * by source id, the favours read from exchange lines, and when a resident may ask a player for
 * what it needs. Pure functions over hand-made memories; no model takes part.
 */
final class DealingsTest {
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final UUID PLAYER = new UUID(1, 3);
    private static final UUID OTHER = new UUID(1, 4);
    private static final Instant NOW = Instant.parse("2026-11-15T09:00:00Z");
    private static final VillagerMindContext.Wishlist HUNGRY = new VillagerMindContext.Wishlist(ApiOutcome.SUCCESS,
            "ok", List.of(new VillagerMindContext.Wish(true, "food", List.of("minecraft:bread"), 6, 1, "hungry"),
            new VillagerMindContext.Wish(false, "comfort", List.of("minecraft:white_wool"), 2, 0, "bed")));
    private int next;

    @Test
    void likingMakesAnOptionalFavourPossibleWithoutInferringDebtOrLooseningPrices() {
        var liked = stored(PLAYER, "liked", ai.epic.minds.memory.ConversationRecollection.REGARD, NOW);
        var block = Dealings.block(List.of(liked), PLAYER, Optional.empty(), HUNGRY, false, "Hello", NOW).orElseThrow();
        assertTrue(block.get("you_like_this_player").getAsBoolean());
        assertTrue(block.get("optional_favour").getAsString().contains("price and consent"));
        assertFalse(block.has("you_owe_them_a_favour"));
        assertFalse(block.has("they_owe_you_a_favour"));
        var neutral = stored(PLAYER, "neutral", ai.epic.minds.memory.ConversationRecollection.REGARD, NOW);
        assertTrue(Dealings.block(List.of(neutral), PLAYER, Optional.empty(), HUNGRY, false, "Hello", NOW).isEmpty());
    }

    @Test
    void aPromiseIsKeptOnlyWhenItsMakersOwnLinesHoldIt() {
        List<PublishedDialogue> turns = List.of(turn("Can you spare some bread?",
                "Come back at dusk and I will keep two loaves of bread for you, Garrick."),
                turn("I'll bring you three wheat tomorrow in return.", "That would be kind."));
        Set<String> names = Set.of("garrick", "mara");

        assertTrue(Dealings.accepted(promise("I promised Garrick two loaves of bread at dusk."), turns, names, Map.of()));
        assertTrue(Dealings.accepted(promise("Garrick promised to bring me three wheat tomorrow."), turns, names,
                Map.of()));
        // The player's promise written as the resident's, and the resident's as the player's: neither side said it.
        assertFalse(Dealings.accepted(promise("I promised Garrick three wheat tomorrow."), turns, names, Map.of()));
        assertFalse(Dealings.accepted(promise("Garrick promised me two loaves of bread at dusk."), turns, names,
                Map.of()));
        // Nobody spoke of iron.
        assertFalse(Dealings.accepted(promise("I promised Garrick an iron pickaxe."), turns, names, Map.of()));
        // Anything else is not this rule's to judge.
        assertTrue(Dealings.accepted(new ConversationMemory("Garrick asked after iron.", "trade", false), turns,
                names, Map.of()));
    }

    @Test
    void aResidentsPromiseOfMoreThanItCouldPartWithIsRefused() {
        List<PublishedDialogue> turns = List.of(turn("Spare me some bread?", "I can give you two bread, or five bread "
                + "tomorrow."));
        Map<String, Integer> counts = Map.of("bread", 3, "wheat seeds", 10);

        assertTrue(Dealings.accepted(promise("I promised the traveller two bread."), turns, Set.of(), counts));
        assertFalse(Dealings.accepted(promise("I promised the traveller five bread tomorrow."), turns, Set.of(),
                counts));
        assertFalse(Dealings.accepted(promise("I promised the traveller 5 breads tomorrow."), turns, Set.of(), counts));
        // What the context did not count is not judged here; nor is what a player promises.
        assertTrue(Dealings.accepted(promise("I promised the traveller five bread tomorrow."), turns, Set.of(),
                Map.of()));
        List<PublishedDialogue> theirs = List.of(turn("I will bring you five bread tomorrow.", "Thank you."));
        assertTrue(Dealings.accepted(promise("The traveller promised to bring me five bread tomorrow."), theirs,
                Set.of(), counts));
    }

    @Test
    void anOpenPromiseIsClosedByTheLineMadeFromItsOwnSourceAndLapsesAfterAWeek() {
        ActorMemoryEntry older = stored(PLAYER, "I promised the traveller two loaves.", ai.epic.minds.memory.ConversationMemory.PROMISE,
                NOW.minus(Duration.ofDays(2)));
        ActorMemoryEntry newer = stored(PLAYER, "The traveller promised to bring me wheat.", ai.epic.minds.memory.ConversationMemory.PROMISE,
                NOW.minus(Duration.ofHours(1)));
        ActorMemoryEntry stale = stored(PLAYER, "I promised the traveller a map.", ai.epic.minds.memory.ConversationMemory.PROMISE,
                NOW.minus(Duration.ofDays(8)));
        ActorMemoryEntry another = stored(OTHER, "I promised Orrin a bucket.", ai.epic.minds.memory.ConversationMemory.PROMISE, NOW);

        assertEquals(List.of(newer, older), Dealings.openPromises(List.of(another, newer, older, stale), PLAYER, NOW));

        ActorMemoryEntry closed = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(
                ai.epic.minds.memory.ConversationRecollection.settledPromiseSourceId(older.source().sourceId()), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,
                NOW), Dealings.settledLine(older.summary(), true), NOW, Optional.of(PLAYER),
                Optional.of(ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED), false, java.util.Optional.empty());
        assertEquals(List.of(newer), Dealings.openPromises(List.of(closed, another, newer, older, stale), PLAYER, NOW));
        assertEquals("I promised the traveller two loaves. That promise was kept.", closed.summary());
        assertNotEquals(ai.epic.minds.memory.ConversationRecollection.settledPromiseSourceId(older.source().sourceId()),
                ai.epic.minds.memory.ConversationRecollection.settledPromiseSourceId(newer.source().sourceId()));

        JsonObject first = Dealings.openInput(List.of(newer, older)).get(0).getAsJsonObject();
        assertEquals("p1", first.get("promise").getAsString());
        assertEquals(newer.summary(), first.get("text").getAsString());
    }

    @Test
    void aFavourIsOwedByTheNewerGiftAndAPaymentForTalkIsNone() {
        ActorMemoryEntry given = lived(PLAYER, "A player gave me 3 bread.", "trade", NOW.minus(Duration.ofHours(3)));
        ActorMemoryEntry present = lived(PLAYER, "A player had 1 bread from me as a gift.", "trade",
                NOW.minus(Duration.ofHours(1)));

        assertEquals("you_owe_them_a_favour", key(block(List.of(given), Optional.empty(), false, "Hello")));
        assertEquals("they_owe_you_a_favour", key(block(List.of(present, given), Optional.empty(), false, "Hello")));

        ActorMemoryEntry paid = lived(PLAYER, "A player gave me 2 emerald.", "trade", NOW.minus(Duration.ofMinutes(30)));
        ActorMemoryEntry receipt = stored(PLAYER, "Orrin", PaidTalkReceipt.TOPIC, NOW.minus(Duration.ofMinutes(29)));
        assertTrue(Dealings.block(List.of(receipt, paid), PLAYER, Optional.empty(), HUNGRY, false, "Hello", NOW)
                .isEmpty());
        ActorMemoryEntry lastMonth = lived(PLAYER, "A player gave me 3 bread.", "trade", NOW.minus(Duration.ofDays(9)));
        assertTrue(Dealings.block(List.of(lastMonth), PLAYER, Optional.empty(), HUNGRY, false, "Hello", NOW)
                .isEmpty());
    }

    @Test
    void aResidentAsksForWhatItNeedsWithItsCountOnlyOnAFriendlyFirstTurn() {
        JsonObject asked = block(List.of(), Optional.empty(), true, "Good morning!").getAsJsonObject(
                "you_may_ask_them_for");
        assertEquals("bread", asked.get("thing").getAsString());
        assertEquals(5, asked.get("count").getAsInt());
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), HUNGRY, true, FirstWords.CAME_UP, NOW)
                .isPresent());

        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), HUNGRY, false, "And then?", NOW).isEmpty());
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), HUNGRY, true, FirstWords.STRUCK, NOW).isEmpty());
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), HUNGRY, true, FirstWords.DANGER, NOW).isEmpty());
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.of("Garrick is a liar and a cheat."), HUNGRY, true,
                "Hello", NOW).isEmpty());
        ActorMemoryEntry struck = lived(PLAYER, "A player struck me.", CoreEventMemoryPolicy.ATTACK_TOPIC,
                NOW.minus(Duration.ofDays(20)));
        assertTrue(Dealings.block(List.of(struck), PLAYER, Optional.empty(), HUNGRY, true, "Hello", NOW).isEmpty());
        // A want is no need, and an unread wishlist gives nothing to ask for.
        VillagerMindContext.Wishlist wants = new VillagerMindContext.Wishlist(ApiOutcome.SUCCESS, "ok", List.of(
                new VillagerMindContext.Wish(false, "comfort", List.of("minecraft:white_wool"), 2, 0, "bed")));
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), wants, true, "Hello", NOW).isEmpty());
        assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), VillagerMindContext.Wishlist.NOT_READ, true,
                "Hello", NOW).isEmpty());
    }

    @Test
    void aLineThatAsksTheResidentToDoSomethingGetsNoAskForItsNeed() {
        for (String bidding : List.of("Follow me to the river, please.", "Could you come with me to the mine?",
                "Wait here for me.", "Please show me the way to Ivy.", "Hey, give me two bread.",
                "I need you to guard the gate.", "Let\u2019s go to the well.")) {
            assertTrue(Dealings.asksSomething(bidding), bidding);
            assertTrue(Dealings.block(List.of(), PLAYER, Optional.empty(), HUNGRY, true, bidding, NOW).isEmpty(),
                    bidding);
        }
        for (String talk : List.of("Good morning! How is the watch today?", "Lovely weather.", "Who are you?")) {
            assertFalse(Dealings.asksSomething(talk), talk);
        }
    }

    @Test
    void anOpenPromiseIsShownAndAsksNothingMore() {
        ActorMemoryEntry open = stored(PLAYER, "The traveller promised to bring me wheat.", ai.epic.minds.memory.ConversationMemory.PROMISE,
                NOW.minus(Duration.ofHours(1)));
        JsonObject block = block(List.of(open), Optional.empty(), true, "Hello again!");
        assertEquals(open.summary(), block.getAsJsonArray("promises_between_you").get(0).getAsString());
        assertFalse(block.has("you_may_ask_them_for"));
    }

    private static String key(JsonObject block) {
        return block.keySet().iterator().next();
    }

    @Test
    void aPromiseMadeInConfidenceIsNotShownWhereOthersHearUnlessTheResidentCannotKeepASecret() {
        ActorMemoryEntry secret = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOW), "I promised Garrick to hide his map.", NOW,
                Optional.of(PLAYER), Optional.of(ai.epic.minds.memory.ConversationMemory.PROMISE), true, java.util.Optional.empty());
        List<ActorMemoryEntry> recalled = List.of(secret);
        assertTrue(Dealings.block(recalled, PLAYER, Optional.empty(), HUNGRY, false, "Hello.", NOW, Optional.empty())
                .orElseThrow().has("promises_between_you"), "alone with them it may speak of it");
        assertTrue(Dealings.block(recalled, PLAYER, Optional.empty(), HUNGRY, false, "Hello.", NOW,
                Optional.of(discretion(PersonaTraits.Level.MIDDLE))).isEmpty(), "with others in hearing it keeps it");
        assertTrue(Dealings.block(recalled, PLAYER, Optional.empty(), HUNGRY, false, "Hello.", NOW,
                Optional.of(discretion(PersonaTraits.Level.VERY_LOW))).orElseThrow().has("promises_between_you"),
                "one that cannot keep a secret lets it out, as with any confidence");
    }

    private static PersonaTraits discretion(PersonaTraits.Level level) {
        java.util.EnumMap<PersonaTraits.Trait, PersonaTraits.Level> levels = new java.util.EnumMap<>(PersonaTraits.Trait.class);
        for (PersonaTraits.Trait trait : PersonaTraits.Trait.values()) {
            levels.put(trait, PersonaTraits.Level.MIDDLE);
        }
        levels.put(PersonaTraits.Trait.DISCRETION, level);
        return new PersonaTraits(levels, "wry", List.of("prices and a good bargain", "animals"));
    }

    private static JsonObject block(List<ActorMemoryEntry> recalled, Optional<String> opinion, boolean firstTurn,
                                    String input) {
        return Dealings.block(recalled, PLAYER, opinion, HUNGRY, firstTurn, input, NOW).orElseThrow();
    }

    private static ConversationMemory promise(String text) {
        return new ConversationMemory(text, ai.epic.minds.memory.ConversationMemory.PROMISE, false);
    }

    private PublishedDialogue turn(String player, String resident) {
        return new PublishedDialogue(new UUID(7, next++), ACTOR, CHARACTER, PLAYER, "Sam", player, resident, NOW);
    }

    private ActorMemoryEntry stored(UUID with, String text, String topic, Instant when) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, when), text, when, Optional.of(with),
                Optional.of(topic), false, java.util.Optional.empty());
    }

    private ActorMemoryEntry lived(UUID with, String text, String topic, Instant when) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, when), text, when, Optional.of(with), Optional.of(topic), false, java.util.Optional.empty());
    }
}
