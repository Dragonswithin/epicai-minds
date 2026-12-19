package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks how a memory of what a player did to a character reads to each listener: the words
 * {@link WitnessedDeed} gives it, and that {@link TurnMemories} puts them in as it chooses a
 * turn's memories. The stored lines are the ones the event policies write, with the player
 * unnamed. One who did the deed is told of it as their own ("They attacked me."), whatever name they gave; anyone else
 * by the name the character knows that player by, or as another traveller's, and only as far as its
 * gossip reaches; a deed alone is not a meeting; and a request that has a conversation
 * remembered gets it in the words it calls the player. A deed done often is told once with how
 * often, and a player's deeds have places of their own beside what that player said. One test
 * builds a whole prompt and finds the stored wording nowhere in it; another builds one holding a
 * witnessed deed and village talk and finds the first marked as done to the character and the
 * second as what folk say, recalled of its doer and not set between them. Natures are built by
 * hand; pure values.
 */
final class WitnessedDeedTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final UUID BEA = UUID.fromString("3c8f6a51-64f3-4f1b-9d0c-7a1d2a4b9e11");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private int next;

    @Test
    void aDeedIsGivenTheWordsEachListenerIsDue() {
        ActorMemoryEntry attack = deed(SAM, "A player attacked me.", "danger");
        ActorMemoryEntry sale = deed(SAM, "A player bought 6 bread from me for 2 emerald.", "trade");

        assertEquals("They attacked me.", WitnessedDeed.toTheOneWhoDidIt(attack).summary());
        assertEquals("They traded me 2 emerald for 6 bread.", WitnessedDeed.toTheOneWhoDidIt(sale).summary());
        assertEquals("Garrick attacked me.", WitnessedDeed.by(attack, "Garrick").summary());
        assertEquals("Another traveller attacked me.", WitnessedDeed.by(attack, "another traveller").summary());
        assertEquals("Another traveller traded me 2 emerald for 6 bread.",
                WitnessedDeed.by(sale, "another traveller").summary());
        assertEquals("The traveller attacked me.", WitnessedDeed.whenRemembering(attack, Optional.empty()).summary());
        assertEquals("Garrick attacked me.", WitnessedDeed.whenRemembering(attack, Optional.of("Garrick")).summary());
        assertEquals(Optional.of(SAM), WitnessedDeed.toTheOneWhoDidIt(attack).counterpart(), "whose deed it was is kept");
        assertEquals(Optional.of("danger"), WitnessedDeed.by(attack, "another traveller").topic());
    }

    @Test
    void onlyAMemoryOfWhatAPlayerDidIsReworded() {
        ActorMemoryEntry spoken = told(SAM, "Sam told me a player stole his horse.", "people");
        ActorMemoryEntry ownLife = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), "I had to run from a threat.", NOON);

        assertFalse(WitnessedDeed.is(spoken), "a memory of a conversation is the model's words, never reworded");
        assertSame(spoken, WitnessedDeed.by(spoken, "Garrick"));
        assertSame(spoken, WitnessedDeed.toTheOneWhoDidIt(spoken));
        assertFalse(WitnessedDeed.is(ownLife), "what the body lived through with no player in it has nobody to name");
        assertSame(ownLife, WitnessedDeed.whenRemembering(ownLife, Optional.empty()));
        assertTrue(WitnessedDeed.is(deed(SAM, "A player attacked me.", "danger")));
    }

    @Test
    void theOneWhoDidItIsToldOfTheirOwnDeedAndADeedAloneIsNotAMeeting() {
        ActorMemoryEntry attack = deed(SAM, "A player attacked me.", "danger");

        TurnMemories struck = TurnMemories.select(List.of(attack), SAM, nature(Level.MIDDLE), true, "Good morning!");

        assertEquals(List.of("They attacked me."), struck.remembered().stream().map(ActorMemoryEntry::summary).toList());
        assertFalse(struck.metBefore(), "to have been struck by someone is not to have talked with them");
        assertEquals(List.of(), struck.hearsay());

        ActorMemoryEntry name = told(SAM, "Garrick", ConversationRecollection.NAME);
        ActorMemoryEntry chat = told(SAM, "Garrick told me he is a mapmaker.", "personal");
        TurnMemories known = TurnMemories.select(List.of(chat, attack, name), SAM, nature(Level.MIDDLE), true, "Hello");

        assertEquals(List.of("They attacked me.", "Garrick told me he is a mapmaker."),
                known.remembered().stream().map(ActorMemoryEntry::summary).toList(),
                "to their face the deed is theirs whatever name they gave, and what they did comes first");
        assertTrue(known.metBefore());
        assertEquals(List.of("Garrick told me he is a mapmaker.", "Garrick attacked me."),
                MemoryRequestHints.knownOf(List.of(chat, attack, name), SAM, Optional.of("Garrick")),
                "a memory request is told the deed by the name it calls the player");
        assertEquals(List.of("The traveller attacked me."), MemoryRequestHints.knownOf(List.of(attack), SAM));
    }

    @Test
    void aDeedDoneOftenIsToldOnceAndDeedsNeverTakeThePlacesOfWhatWasSaid() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int count = 0; count < 4; count++) {
            recalled.add(deed(SAM, "A player gave me 3 emerald.", "trade"));
        }
        recalled.add(deed(SAM, "A player attacked me.", "danger"));
        recalled.add(deed(SAM, "A player attacked me.", "danger"));
        recalled.add(deed(SAM, "A player bought 1 spruce log from me for 1 emerald.", "trade"));
        recalled.add(deed(SAM, "A player traded with me.", "trade"));
        for (int index = 0; index < 7; index++) {
            recalled.add(told(SAM, "The traveller told me of place " + index + ".", "places"));
        }

        List<String> toTheDoer = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE), true, "Good morning!")
                .remembered().stream().map(ActorMemoryEntry::summary).toList();
        List<String> toAnother = TurnMemories.select(recalled, ANA, nature(Level.VERY_HIGH), true, "Any news?")
                .hearsay().stream().map(ActorMemoryEntry::summary).toList();

        assertEquals(List.of("They gave me 3 emerald. It happened 4 times.", "They attacked me. It happened twice.",
                "They traded me 1 emerald for 1 spruce log."), toTheDoer.subList(0, TurnMemories.MAX_DEEDS),
                "each deed once, the newest three kinds of them, before anything else");
        assertEquals(TurnMemories.MAX_DEEDS + TurnMemories.MAX_OF_PLAYER, toTheDoer.size(),
                "what they said keeps all its own places: " + toTheDoer);
        assertEquals("The traveller told me of place 0.", toTheDoer.get(TurnMemories.MAX_DEEDS));
        assertEquals(List.of("Another traveller gave me 3 emerald. It happened 4 times.",
                "Another traveller attacked me. It happened twice.",
                "Another traveller traded me 1 emerald for 1 spruce log.", "Another traveller traded with me.",
                "Another traveller told me of place 0.", "Another traveller told me of place 1."), toAnother,
                "another is told each deed once too, and all of it as one other person's, never the listener's");
        assertEquals("The traveller gave me 3 emerald. It happened 4 times.",
                MemoryRequestHints.knownOf(recalled, SAM, Optional.empty()).getFirst());
        ActorMemoryEntry once = deed(SAM, "A player attacked me.", "danger");
        ActorMemoryEntry anas = deed(ANA, "A player attacked me.", "danger");
        assertEquals(List.of(once, anas), WitnessedDeed.gathered(List.of(once, anas)),
                "the same deed by two people is two deeds, and one done once says nothing of how often");
    }

    @Test
    void anotherIsToldOfTheDeedByTheNameTheDoerGaveOrAsAStrangers() {
        ActorMemoryEntry attack = deed(SAM, "A player attacked me.", "danger");
        ActorMemoryEntry name = told(SAM, "Garrick", ConversationRecollection.NAME);

        TurnMemories unnamed = TurnMemories.select(List.of(attack), ANA, nature(Level.VERY_HIGH), true, "Any news?");
        TurnMemories named = TurnMemories.select(List.of(attack, name), ANA, nature(Level.VERY_HIGH), true, "Any news?");
        TurnMemories quiet = TurnMemories.select(List.of(attack, name), ANA, nature(Level.VERY_LOW), true, "Any news?");
        TurnMemories shut = TurnMemories.select(List.of(attack, name), ANA, nature(Level.VERY_HIGH), false, "Any news?");

        assertEquals(List.of("Another traveller attacked me."),
                unnamed.hearsay().stream().map(ActorMemoryEntry::summary).toList());
        assertEquals(List.of("Garrick attacked me."), named.hearsay().stream().map(ActorMemoryEntry::summary).toList());
        assertEquals(List.of(), named.remembered(), "another player's deed is never among the character's own for this one");
        assertEquals(List.of(), quiet.hearsay(), "one who says nothing of others says nothing of this either");
        assertEquals(1, quiet.withheld());
        assertEquals(List.of(), shut.hearsay(), "with sharing switched off no deed of another player is passed on");
    }

    @Test
    void aPromptSetsTheDoersDeedsApartMarksAnothersAsLivedAndHoldsTheStoredWordingNowhere() {
        ActorMemoryEntry attack = deed(SAM, "A player attacked me.", "danger");
        ActorMemoryEntry anas = deed(ANA, "A player had 2 bread from me as a gift.", "trade");
        ActorMemoryEntry chat = told(SAM, "The traveller asked after the well.", "places");
        ActorMemoryEntry anasWord = told(ANA, "The traveller told me she sells wool.", "trade");
        TurnMemories chosen = TurnMemories.select(List.of(chat, attack, anas, anasWord), SAM, nature(Level.VERY_HIGH),
                true, "Good morning!");
        VillagerMindContext resident = new VillagerMindContext(ACTOR, CHARACTER, "Bob", "farmer", "male", "home",
                "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");

        LanguageModelRequest request = PlayerDialogueGrounding.ground(PlayerDialogueGrounding.dialogue(
                new ActorMemoryBindings(1).bind(ACTOR, CHARACTER), new UUID(7, 7), SAM, "SamAccount", "Good morning!",
                chosen, List.of(), Optional.empty(), Optional.empty(), Optional.empty()), resident);

        assertTrue(request.context().contains("\"what_has_happened_between_you_and_them\":[\"They attacked me.\"]"),
                request.context());
        assertTrue(request.context().contains(
                "\"mention_only_if_it_comes_up_you_remember\":[\"The traveller asked after the well.\"]"),
                "what was only said stays among its recollections: " + request.context());
        assertTrue(request.context().contains(
                "{\"known\":\"Another traveller had 2 bread from me as a gift.\",\"this_was_done_to_you_by_someone_other_than_them\":true}"),
                request.context());
        assertTrue(request.context().contains("{\"known\":\"Another traveller told me she sells wool.\"}"),
                "what another player said is not marked as lived, and is said of the same other person: "
                        + request.context());
        assertFalse(request.context().toLowerCase(java.util.Locale.ROOT).contains("a player"),
                "the stored wording is never what a model reads");
        assertTrue(request.instruction().contains("What has happened between you"));
    }

    @Test
    void villageTalkIsMarkedAsWhatFolkSayAndAWitnessedDeedAsLived() {
        ActorMemoryEntry seen = deed(ANA, "A player was building with sponge near me.", "places");
        ActorMemoryEntry talk = deed(BEA, "A player was building with sponge in the village, folk here say.",
                ActorMemoryEntry.VILLAGE_TALK_TOPIC);
        ActorMemoryEntry theirs = deed(SAM, "A player was building with oak planks by the village bell, folk here say.",
                ActorMemoryEntry.VILLAGE_TALK_TOPIC);
        TurnMemories chosen = TurnMemories.select(List.of(seen, talk, theirs), SAM, nature(Level.VERY_HIGH), true,
                "Who has been building?");
        VillagerMindContext resident = new VillagerMindContext(ACTOR, CHARACTER, "Aaron", "weaver", "male", "home",
                "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");

        String context = PlayerDialogueGrounding.ground(PlayerDialogueGrounding.dialogue(
                new ActorMemoryBindings(1).bind(ACTOR, CHARACTER), new UUID(7, 7), SAM, "SamAccount",
                "Who has been building?", chosen, List.of(), Optional.empty(), Optional.empty(), Optional.empty()),
                resident).context();

        assertTrue(context.contains("{\"known\":\"Another traveller was building with sponge near me.\","
                + "\"this_was_done_to_you_by_someone_other_than_them\":true}"), context);
        assertTrue(context.contains(" was building with sponge in the village, folk here say.\","
                + "\"folk_in_your_village_say_this_and_you_did_not_see_it\":true}"), context);
        assertFalse(context.contains("what_has_happened_between_you_and_them"),
                "what folk say this one did is not something that passed between them: " + context);
        assertTrue(context.contains("\"mention_only_if_it_comes_up_you_remember\":[\"They were building with oak "
                + "planks by the village bell, folk here say.\"]"), "it is recalled of them as talk: " + context);
        assertTrue(WitnessedDeed.livedThrough(seen));
        assertFalse(WitnessedDeed.livedThrough(talk));
        assertTrue(WitnessedDeed.villageTalk(talk));
    }

    @Test
    void villageTalkIsPassedOnAsTalkOfWhoIsBuildingWhat() {
        ActorMemoryEntry talk = deed(BEA, "A player was building with sponge in the village, folk here say.",
                ActorMemoryEntry.VILLAGE_TALK_TOPIC);
        EnumMap<Trait, Level> middle = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            middle.put(trait, Level.MIDDLE);
        }
        PersonaTraits builders = new PersonaTraits(middle, "wry", List.of("who is building what", "animals"));

        assertEquals(1, TurnMemories.select(List.of(talk), SAM, builders, true, "Any news?").hearsay().size(),
                "one fond of talk of building passes it on");
        assertEquals(List.of(), TurnMemories.select(List.of(talk), SAM, nature(Level.MIDDLE), true, "Any news?")
                .hearsay(), "one whose subjects are others keeps it");
    }

    /** A nature in the middle of every scale but gossip, that likes to talk about prices and animals. */
    private static PersonaTraits nature(Level gossip) {
        EnumMap<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.MIDDLE);
        }
        levels.put(Trait.GOSSIP, gossip);
        return new PersonaTraits(levels, "wry", List.of("prices and a good bargain", "animals"));
    }

    /** A memory made from an event about this player, as ingestion stores it. */
    private ActorMemoryEntry deed(UUID player, String line, String topic) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), line, NOON, Optional.of(player), Optional.of(topic), false, java.util.Optional.empty());
    }

    private ActorMemoryEntry told(UUID player, String text, String topic) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(player),
                Optional.of(topic), false, java.util.Optional.empty());
    }
}
