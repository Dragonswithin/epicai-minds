package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks the gossip rule: which of a character's memories one turn's prompt may hold for the
 * player it is speaking with, at every level of gossip and discretion, with sharing switched off,
 * and for memories that cannot be attributed; which of that player's own memories come to
 * mind for the line being answered; and whose names it may own to knowing while it says nothing
 * of them. Natures are built by hand so each level is exact;
 * one test draws real natures to show that a village holds both kinds of resident. Pure values:
 * nothing is recalled from storage and no model decides anything here.
 */
final class TurnMemoriesTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private int next;

    @Test
    void uuidMeetingRecognisesOnlyTheSpeakerAndNeverLeaksMetadataAsMemoryOrGossip() {
        var metadata = new ActorMemoryEntry(ACTOR, CHARACTER,
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, NOON),
                "Hidden encounter metadata.", NOON, Optional.of(SAM), Optional.of("met_player"), false, java.util.Optional.empty());
        var toSam = TurnMemories.select(List.of(metadata), SAM, nature(Level.VERY_HIGH, Level.VERY_LOW), true);
        assertTrue(toSam.metBefore());
        assertTrue(toSam.remembered().isEmpty());
        assertTrue(toSam.hearsay().isEmpty());
        var toAna = TurnMemories.select(List.of(metadata), ANA, nature(Level.VERY_HIGH, Level.VERY_LOW), true);
        assertFalse(toAna.metBefore());
        assertTrue(toAna.hearsay().isEmpty());
        assertTrue(MemoryRequestHints.knownOf(List.of(metadata), SAM).isEmpty());
    }

    @Test
    void whatAPlayerToldTheCharacterAndWhatItLivedThroughAreRememberedForThatPlayer() {
        ActorMemoryEntry mapmaker = told(SAM, "Sam told me he is a mapmaker.", "personal", false);
        ActorMemoryEntry secret = told(SAM, "Sam asked me to keep his hoard a secret.", "personal", true);
        ActorMemoryEntry attack = lived("A zombie attacked me.");
        ActorMemoryEntry anas = told(ANA, "Ana told me she sells wool.", "trade", false);
        ActorMemoryEntry unattributed = unattributed("Someone said to me: \"I hid the key\"");

        TurnMemories chosen = TurnMemories.select(List.of(mapmaker, secret, attack, anas, unattributed), SAM,
                nature(Level.VERY_LOW, Level.MIDDLE), true);

        assertEquals(List.of(mapmaker, secret, attack), chosen.remembered(),
                "a player's own confidence is theirs to hear again");
        assertEquals(List.of(), chosen.hearsay());
        assertEquals(1, chosen.withheld(), "what Ana said is known and kept; the unattributed line is nobody's");
        List<ActorMemoryEntry> recalled = List.of(mapmaker, secret, attack, anas, unattributed);
        assertEquals(List.of("Sam told me he is a mapmaker.", "Sam asked me to keep his hoard a secret."),
                MemoryRequestHints.knownOf(recalled, SAM));
        assertEquals(List.of("Ana told me she sells wool."), MemoryRequestHints.knownOf(recalled, ANA));
    }

    @Test
    void anUnattributedConversationMemoryIsShownToNobodyWhateverTheNature() {
        ActorMemoryEntry unattributed = unattributed("I told Sam: \"The hoard is under the oak\"");

        for (UUID player : List.of(SAM, ANA)) {
            TurnMemories chosen = TurnMemories.select(List.of(unattributed), player,
                    nature(Level.VERY_HIGH, Level.VERY_LOW), true);
            assertEquals(TurnMemories.NONE, chosen);
        }
    }

    @Test
    void aPlayersMemoriesLeaveRoomForWhatTheBodyLivedThroughAndTheWholeIsBounded() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 9; index++) {
            recalled.add(told(SAM, "Sam told me thing " + index + ".", "other", false));
        }
        for (int index = 0; index < 5; index++) {
            recalled.add(lived("Event " + index + "."));
        }

        TurnMemories chosen = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.MIDDLE), true);

        assertEquals(TurnMemories.MAX_REMEMBERED, chosen.remembered().size());
        assertEquals(recalled.subList(0, TurnMemories.MAX_OF_PLAYER), chosen.remembered().subList(0, 6),
                "the newest six of the player's");
        assertEquals(recalled.subList(9, 11), chosen.remembered().subList(6, 8), "then the newest events");
        assertEquals(9, MemoryRequestHints.knownOf(recalled, SAM).size(),
                "a memory request is told of more than the prompt holds, so old ground is not stored twice");
        List<ActorMemoryEntry> many = new ArrayList<>();
        for (int index = 0; index < 20; index++) {
            many.add(told(SAM, "Sam told me more " + index + ".", "other", false));
        }
        assertEquals(MemoryRequestHints.MAX_KNOWN, MemoryRequestHints.knownOf(many, SAM).size());
        assertEquals("Sam told me more 0.", MemoryRequestHints.knownOf(many, SAM).getFirst());
    }

    @Test
    void aRegardIsNeverShownNorPassedOnNorWrittenAgain() {
        ActorMemoryEntry sams = told(SAM, "liked", ConversationRecollection.REGARD, false);
        ActorMemoryEntry anas = told(ANA, "enemy", ConversationRecollection.REGARD, false);
        TurnMemories chosen = TurnMemories.select(List.of(sams, anas), SAM, nature(Level.VERY_HIGH, Level.VERY_LOW),
                true);
        assertEquals(List.of(), chosen.remembered());
        assertEquals(List.of(), chosen.hearsay());
        assertEquals(0, chosen.withheld());
        assertEquals(List.of(), MemoryRequestHints.knownOf(List.of(sams), SAM));
    }

    @Test
    void aPromiseIsShownApartToItsOwnPlayerAndPassedOnToAnotherOnlyAsPersonalTalk() {
        ActorMemoryEntry sams = told(SAM, "Sam promised to bring me three wheat.", ai.epic.minds.memory.ConversationMemory.PROMISE, false);
        ActorMemoryEntry anas = told(ANA, "I promised Ana two loaves.", ai.epic.minds.memory.ConversationMemory.PROMISE, false);
        ActorMemoryEntry said = told(SAM, "Sam told me he farms by the river.", "personal", false);

        TurnMemories toSam = TurnMemories.select(List.of(sams, anas, said), SAM, nature(Level.MIDDLE, Level.MIDDLE),
                true);
        assertEquals(List.of(said), toSam.remembered());
        assertEquals(List.of(anas), toSam.hearsay());
        assertEquals(List.of(), TurnMemories.select(List.of(sams, anas), SAM, nature(Level.LOW, Level.MIDDLE), true)
                .hearsay(), "a character that talks only of what it likes keeps another's promise to itself");
    }

    @Test
    void anOlderMemoryThatBearsOnTheLineComesToMindBeforeTheMerelyNewer() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 7; index++) {
            recalled.add(told(SAM, "Sam told me the weather was fine on day " + index + ".", "weather", false));
        }
        ActorMemoryEntry horse = told(SAM, "Sam told me his lost brown horse is named Bramble.", "animals", false);
        ActorMemoryEntry town = told(SAM, "Sam told me he comes from the town of Quillhaven.", "personal", false);
        ActorMemoryEntry horses = told(SAM, "Sam asked me whether the stable takes in horses, named or not.", "animals", false);
        recalled.addAll(List.of(horse, town, horses));
        PersonaTraits nature = nature(Level.MIDDLE, Level.MIDDLE);

        List<ActorMemoryEntry> small = TurnMemories.select(recalled, SAM, nature, true, "Hello again!").remembered();
        assertEquals(recalled.subList(0, 6), small, "nothing asked after: the newest six, as before");
        assertEquals(small, TurnMemories.select(recalled, SAM, nature, true).remembered());

        List<ActorMemoryEntry> asked = TurnMemories.select(recalled, SAM, nature, true,
                "Do you remember what my horse was NAMED?").remembered();
        assertEquals(List.of(recalled.get(0), recalled.get(1), recalled.get(2), recalled.get(3), horse, horses), asked,
                "the newest three, the two that bear on the question, then the next newest, in their own order");

        List<ActorMemoryEntry> home = TurnMemories.select(recalled, SAM, nature, true, "Which town am I from?").remembered();
        assertTrue(home.contains(town) && !home.contains(horse), "one match takes one place: " + home);
        assertEquals(6, home.size());
    }

    @Test
    void whatTheBodyLivedThroughNeverCrowdsOutTheOneInFrontOfIt() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 9; index++) {
            recalled.add(lived("Event " + index + "."));
        }
        for (int index = 0; index < 7; index++) {
            recalled.add(told(SAM, "Sam told me thing " + index + ".", "other", false));
        }

        List<ActorMemoryEntry> remembered = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.MIDDLE), true)
                .remembered();

        assertEquals(recalled.subList(0, 2), remembered.subList(0, 2), "the two newest events");
        assertEquals(recalled.subList(9, 15), remembered.subList(2, 8), "and six of the player's, though they are older");
    }

    @Test
    void howMuchIsPassedOnAndAboutWhatFollowsTheTasteForGossip() {
        ActorMemoryEntry trade = told(ANA, "Ana told me wool is dear this year.", "trade", false);
        ActorMemoryEntry person = told(ANA, "Ana told me she comes from the coast.", "personal", false);
        ActorMemoryEntry animals = told(ANA, "Ana told me she lost a goat.", "animals", false);
        ActorMemoryEntry danger = told(ANA, "Ana told me she saw a creeper by the well.", "danger", false);
        ActorMemoryEntry untopical = told(ANA, "Ana told me she likes the colour green.", "other", false);
        List<ActorMemoryEntry> recalled = new ArrayList<>(List.of(trade, person, animals, danger, untopical));
        for (int index = 0; index < 4; index++) {
            recalled.add(told(ANA, "Ana told me more " + index + ".", "food", false));
        }

        TurnMemories none = TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.MIDDLE), true);
        assertEquals(List.of(), none.hearsay());
        assertEquals(9, none.withheld());
        assertFalse(none.eager());

        TurnMemories little = TurnMemories.select(recalled, SAM, nature(Level.LOW, Level.MIDDLE), true);
        assertEquals(List.of(trade), little.hearsay(), "one thing, on a subject it likes to talk about");
        assertEquals(8, little.withheld());
        assertFalse(little.eager());

        TurnMemories some = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.MIDDLE), true);
        assertEquals(List.of(trade, person), some.hearsay(), "two, on its subjects or about the person");
        assertFalse(some.eager(), "it waits to be asked");

        TurnMemories much = TurnMemories.select(recalled, SAM, nature(Level.HIGH, Level.MIDDLE), true);
        assertEquals(List.of(trade, person, animals, danger), much.hearsay(), "four, on anything");
        assertTrue(much.eager(), "a gossip brings it up");

        TurnMemories all = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.MIDDLE), true);
        assertEquals(recalled.subList(0, 6), all.hearsay(), "six at most, however much it knows");
        assertEquals(0, all.withheld(), "what a gossip had no room for this turn is not something it keeps back");
        assertEquals(7, some.withheld(), "one who says little keeps back what it knows beyond its two");
    }

    @Test
    void aLittleGossipPassesOnNothingOutsideItsSubjects() {
        List<ActorMemoryEntry> recalled = List.of(told(ANA, "Ana told me she comes from the coast.", "personal", false),
                told(ANA, "Ana told me she saw a creeper.", "danger", false));

        TurnMemories little = TurnMemories.select(recalled, SAM, nature(Level.LOW, Level.VERY_LOW), true);

        assertEquals(List.of(), little.hearsay());
        assertEquals(2, little.withheld());
    }

    @Test
    void aConfidenceIsPassedOnOnlyByACharacterThatCannotKeepOne() {
        ActorMemoryEntry hoard = told(ANA, "Ana told me in confidence where her hoard is.", "trade", true);
        ActorMemoryEntry debt = told(ANA, "Ana told me in confidence that she owes Tom.", "trade", true);
        ActorMemoryEntry wool = told(ANA, "Ana told me wool is dear this year.", "trade", false);
        List<ActorMemoryEntry> recalled = List.of(hoard, debt, wool);

        for (Level discreet : List.of(Level.MIDDLE, Level.HIGH, Level.VERY_HIGH)) {
            TurnMemories kept = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, discreet), true);
            assertEquals(List.of(wool), kept.hearsay(), "even a great gossip keeps a confidence at " + discreet);
            assertEquals(0, kept.confidencesPassedOn());
            assertEquals(2, kept.withheld());
        }

        TurnMemories loose = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.LOW), true);
        assertEquals(List.of(hoard, wool), loose.hearsay(), "a loose tongue lets one slip");
        assertEquals(1, loose.confidencesPassedOn());
        assertEquals(1, loose.withheld(), "and keeps the other");

        TurnMemories leaky = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.VERY_LOW), true);
        assertEquals(recalled, leaky.hearsay());
        assertEquals(2, leaky.confidencesPassedOn());

        TurnMemories silent = TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.VERY_LOW), true);
        assertEquals(List.of(), silent.hearsay(), "one who never talks of others tells no secrets either");
    }

    @Test
    void withSharingSwitchedOffNobodyPassesAnythingOn() {
        List<ActorMemoryEntry> recalled = List.of(told(ANA, "Ana told me wool is dear this year.", "trade", false),
                told(ANA, "Ana told me in confidence where her hoard is.", "trade", true),
                told(SAM, "Sam told me he is a mapmaker.", "personal", false));

        TurnMemories chosen = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.VERY_LOW), false);

        assertEquals(List.of(), chosen.hearsay());
        assertEquals(2, chosen.withheld());
        assertFalse(chosen.eager());
        assertEquals(List.of(recalled.get(2)), chosen.remembered(), "what a player told it is still remembered for them");
    }

    @Test
    void anEventThatNamesAnotherPlayerIsAlsoAboutThatPlayer() {
        ActorMemoryEntry attack = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), "Ana attacked me.", NOON, Optional.of(ANA),
                Optional.of("danger"), false, java.util.Optional.empty());

        assertEquals(List.of(), TurnMemories.select(List.of(attack), SAM, nature(Level.VERY_LOW, Level.MIDDLE), true)
                .remembered(), "to Sam it is talk about Ana");
        assertEquals(List.of(attack), TurnMemories.select(List.of(attack), SAM, nature(Level.HIGH, Level.MIDDLE), true)
                .hearsay());
        assertEquals(List.of(attack), TurnMemories.select(List.of(attack), ANA, nature(Level.VERY_LOW, Level.MIDDLE),
                true).remembered(), "to Ana it is what she did");
    }

    @Test
    void aVillageOfDrawnNaturesHoldsThoseWhoTellAndThoseWhoKeepAConfidence() {
        List<ActorMemoryEntry> recalled = List.of(told(ANA, "Ana told me in confidence where her hoard is.", "personal", true),
                told(ANA, "Ana told me she comes from the coast.", "personal", false));
        int tellNothing = 0;
        int tellSomething = 0;
        int breakTheConfidence = 0;
        for (int index = 0; index < 400; index++) {
            TurnMemories chosen = TurnMemories.select(recalled, SAM, PersonaTraits.of(new UUID(42, index)), true);
            if (chosen.hearsay().isEmpty()) {
                tellNothing++;
            } else {
                tellSomething++;
            }
            if (chosen.confidencesPassedOn() > 0) {
                breakTheConfidence++;
            }
        }

        assertTrue(tellNothing > 40, "some residents never pass anything on: " + tellNothing);
        assertTrue(tellSomething > 150, "many pass something on: " + tellSomething);
        assertTrue(breakTheConfidence > 20 && breakTheConfidence < 140,
                "a minority break a confidence: " + breakTheConfidence);
    }

    @Test
    void theNewestOpinionOfThePlayerIsSetApartAndOlderOnesArePassedOver() {
        ActorMemoryEntry now = told(SAM, "Sam is open-handed and I think well of him.", ConversationRecollection.OPINION, false);
        ActorMemoryEntry fact = told(SAM, "Sam gave me an iron hoe.", "work", false);
        ActorMemoryEntry before = told(SAM, "Sam is a stranger I know little of.", ConversationRecollection.OPINION, false);

        TurnMemories chosen = TurnMemories.select(List.of(now, fact, before), SAM, nature(Level.MIDDLE, Level.MIDDLE), true);

        assertEquals(Optional.of("Sam is open-handed and I think well of him."), chosen.opinion());
        assertTrue(chosen.metBefore());
        assertEquals(List.of(fact), chosen.remembered(), "an opinion is not one of the things it recalls being told");
        assertEquals(List.of("Sam gave me an iron hoe."), MemoryRequestHints.knownOf(List.of(now, fact, before), SAM));

        TurnMemories stranger = TurnMemories.select(List.of(now, fact, before, lived("A zombie attacked me.")), ANA,
                nature(Level.VERY_LOW, Level.MIDDLE), true);
        assertEquals(Optional.empty(), stranger.opinion());
        assertFalse(stranger.metBefore(), "what it lived through is no acquaintance with this player");
        assertEquals(2, stranger.withheld(), "its view of Sam and what Sam gave it; the older view counts for nothing");

        TurnMemories viewOnly = TurnMemories.select(List.of(now), SAM, nature(Level.MIDDLE, Level.MIDDLE), true);
        assertTrue(viewOnly.metBefore());
        assertTrue(viewOnly.remembered().isEmpty());
    }

    @Test
    void whatItThinksOfSomeoneElseIsPassedOnAsTalkAboutThePerson() {
        ActorMemoryEntry view = told(ANA, "Ana drives a hard bargain and I do not trust her.", ConversationRecollection.OPINION,
                false);
        ActorMemoryEntry older = told(ANA, "Ana seems pleasant enough.", ConversationRecollection.OPINION, false);

        assertEquals(List.of(), TurnMemories.select(List.of(view, older), SAM, nature(Level.LOW, Level.MIDDLE), true)
                .hearsay(), "one who says little passes on only its favourite subjects");
        assertEquals(List.of(view), TurnMemories.select(List.of(view, older), SAM, nature(Level.MIDDLE, Level.MIDDLE), true)
                .hearsay(), "the newest view only");
        assertEquals(List.of(view), TurnMemories.select(List.of(view, older), SAM, nature(Level.VERY_HIGH, Level.MIDDLE),
                true).hearsay());
        assertEquals(Optional.empty(), TurnMemories.select(List.of(view), SAM, nature(Level.VERY_HIGH, Level.MIDDLE), true)
                .opinion(), "a view of Ana is no view of Sam");
    }

    @Test
    void whatWasToldInConfidenceIsLeftUnspokenWhileOthersCanHearUnlessTheCharacterCannotHoldItsTongue() {
        List<ActorMemoryEntry> recalled = List.of(
                told(SAM, "Sam asked me to keep his hoard a secret.", "personal", true),
                told(SAM, "Sam keeps a grey horse.", "animals", false),
                told(SAM, "Sam told me, between us, that he owes the smith.", "trade", true));

        TurnMemories alone = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.HIGH), true, "", false);
        assertEquals(3, alone.remembered().size(), "alone with the one who told it, a confidence is remembered");
        assertEquals(0, alone.unspoken());

        TurnMemories heard = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.HIGH), true, "", true);
        assertEquals(List.of("Sam keeps a grey horse."),
                heard.remembered().stream().map(ActorMemoryEntry::summary).toList());
        assertEquals(2, heard.unspoken());
        assertTrue(heard.metBefore());

        TurnMemories loose = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.LOW), true, "", true);
        assertEquals(2, loose.remembered().size(), "a loose tongue lets one out");
        assertEquals(1, loose.unspoken());

        TurnMemories blab = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.VERY_LOW), true, "", true);
        assertEquals(3, blab.remembered().size(), "one that cannot keep a secret says it in front of anyone");
        assertEquals(0, blab.unspoken());
    }

    @Test
    void aCharacterKnowsPlayersByTheNamesTheyGaveAndANameIsNeitherAMemoryNorHearsay() {
        List<ActorMemoryEntry> recalled = List.of(
                told(SAM, "Aldous", ConversationRecollection.NAME, false),
                told(ANA, "Ana of the mill", ConversationRecollection.NAME, false),
                told(SAM, "The traveller told me he is a mapmaker.", "personal", false),
                told(SAM, "Garrick", ConversationRecollection.NAME, false),
                told(SAM, "aldous", ConversationRecollection.NAME, false),
                told(ANA, "Ana", ConversationRecollection.NAME, false));

        TurnMemories chosen = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.VERY_LOW), true);

        assertEquals(Optional.of("Aldous"), chosen.names().ofThisOne(), "the newest name they gave");
        assertEquals(List.of("Garrick"), chosen.names().earlier(), "an earlier one is kept, a repeat of the same is not");
        assertEquals(Map.of(ANA, "Ana of the mill"), chosen.names().ofOthers());
        assertTrue(chosen.metBefore());
        assertEquals(List.of("The traveller told me he is a mapmaker."),
                chosen.remembered().stream().map(ActorMemoryEntry::summary).toList());
        assertTrue(chosen.hearsay().isEmpty(), "what it knows somebody as is never passed on as news of them");
        assertEquals(0, chosen.withheld());
        assertEquals(List.of("The traveller told me he is a mapmaker."), MemoryRequestHints.knownOf(recalled, SAM));

        assertEquals(TurnMemories.Names.NONE,
                TurnMemories.select(List.of(told(SAM, "Sam keeps a horse.", "animals", false)), SAM,
                        nature(Level.MIDDLE, Level.MIDDLE), true).names());
    }

    @Test
    void whoeverTheLineAsksAfterByNameComesToMindBeforeNewerTalkOfOthers() {
        UUID bob = UUID.fromString("7b1f6d0e-98f4-4f0b-8f0a-2f5a6d1c9e33");
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            recalled.add(told(bob, "Bob told me of his harvest, time " + index + ".", "other", false));
        }
        recalled.add(saidOf(NameKey.id("Hilda").orElseThrow(), "Bob says Hilda is a cheat."));
        recalled.add(told(ANA, "Ana keeps bees behind the chalk pit.", "other", false));
        recalled.add(told(ANA, "Ana of the mill", ConversationRecollection.NAME, false));
        recalled.add(told(bob, "Bob", ConversationRecollection.NAME, false));
        PersonaTraits talksOfAnything = nature(Level.HIGH, Level.MIDDLE);

        List<String> unasked = TurnMemories.select(recalled, SAM, talksOfAnything, true, "A fine morning.")
                .hearsay().stream().map(ActorMemoryEntry::summary).toList();
        assertEquals(4, unasked.size());
        assertTrue(unasked.stream().allMatch(text -> text.contains("harvest")), "the newest talk fills what it passes on");

        List<String> ofAna = TurnMemories.select(recalled, SAM, talksOfAnything, true, "do you know ana at all?")
                .hearsay().stream().map(ActorMemoryEntry::summary).toList();
        assertTrue(ofAna.getFirst().contains("bees"), "asked after by name, what it knows of her comes first: " + ofAna);
        assertEquals(4, ofAna.size(), "and no more is passed on than its nature lets it");

        List<String> ofHilda = TurnMemories.select(recalled, SAM, talksOfAnything, true, "What of Hilda's dealings?")
                .hearsay().stream().map(ActorMemoryEntry::summary).toList();
        assertTrue(ofHilda.getFirst().contains("cheat"), "and so does what it has only been told of somebody: " + ofHilda);

        TurnMemories discreet = TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.HIGH), true,
                "Do you know Ana?");
        assertTrue(discreet.hearsay().isEmpty(), "asking by name talks nobody into gossip");
        assertEquals("Ana of the mill", discreet.silentOf().getFirst(), "it owns to knowing her first, and says nothing");
    }

    @Test
    void aNameIsKnownHoweverMuchWasSaidSinceAndAnOldMemoryComesToMindWhenAskedAfter() {
        // Storage hands a turn all it keeps of the one being answered, with the name they gave at the far end.
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 100; index++) {
            recalled.add(told(SAM, "Garrick told me thing " + index + ".", "other", false));
        }
        recalled.add(told(SAM, "Garrick keeps a grey mare called Thistle at the ford.", "animals", false));
        recalled.add(told(SAM, "Garrick", ConversationRecollection.NAME, false));

        TurnMemories chosen = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.MIDDLE), true,
                "How is my mare Thistle?");

        assertEquals(Optional.of("Garrick"), chosen.names().ofThisOne());
        assertTrue(chosen.remembered().stream().map(ActorMemoryEntry::summary)
                        .anyMatch("Garrick keeps a grey mare called Thistle at the ford."::equals),
                "the hundred-and-first memory of this player bears on the line and is chosen");
        assertEquals(TurnMemories.MAX_OF_PLAYER, chosen.remembered().size());
    }

    @Test
    void whatWasSaidOfSomeoneByTheNameTheyGoByIsMetByThemUntilTheCharacterJudgesForItself() {
        UUID garrick = NameKey.id("Garrick").orElseThrow();
        ActorMemoryEntry tale = saidOf(garrick, "Ana says Garrick stole from the storehouse, and I half believe it.");
        ActorMemoryEntry name = told(SAM, "Garrick of Quillhaven", ConversationRecollection.NAME, false);
        PersonaTraits quiet = nature(Level.VERY_LOW, Level.HIGH);

        TurnMemories accused = TurnMemories.select(List.of(tale, name), SAM, quiet, true);
        assertEquals(Optional.of("Ana says Garrick stole from the storehouse, and I half believe it."),
                accused.heardOfThem(), "the one who goes by that name meets what was said of it");
        assertTrue(accused.hearsay().isEmpty(), "and is not told it as news of somebody else");
        assertEquals(0, accused.withheld());

        ActorMemoryEntry older = told(SAM, "Garrick seems honest enough.", ConversationRecollection.OPINION, false);
        assertTrue(TurnMemories.select(List.of(tale, older, name), SAM, quiet, true).heardOfThem().isPresent(),
                "a tale newer than its own view of them still counts");
        ActorMemoryEntry since = told(SAM, "Garrick answered the charge plainly and I believe him.",
                ConversationRecollection.OPINION, false);
        TurnMemories cleared = TurnMemories.select(List.of(since, tale, name), SAM, quiet, true);
        assertEquals(Optional.empty(), cleared.heardOfThem(), "having judged them since, it goes by that");
        assertEquals(Optional.of("Garrick answered the charge plainly and I believe him."), cleared.opinion());

        assertEquals(Optional.empty(), TurnMemories.select(List.of(tale, name), SAM, quiet, false).heardOfThem(),
                "with sharing switched off, talk shapes nothing");
        assertEquals(Optional.empty(), TurnMemories.select(List.of(tale), SAM, quiet, true).heardOfThem(),
                "one who never gave that name is not known by it");
        assertTrue(TurnMemories.select(List.of(told(SAM, "Aldous", ConversationRecollection.NAME, false), tale, name), SAM,
                quiet, true).heardOfThem().isPresent(), "an earlier name they gave still finds them");
        assertTrue(TurnMemories.select(List.of(tale), ANA, quiet, true, "", false, Optional.of("Garrick")).heardOfThem()
                .isPresent(), "a neighbour is known by its own name");
    }

    @Test
    void whatWasSaidOfSomebodyElseIsTalkAboutThemPassedOnAsItsNatureAllows() {
        UUID hilda = NameKey.id("Hilda").orElseThrow();
        List<ActorMemoryEntry> recalled = List.of(
                saidOf(hilda, "Ana says Hilda cheats at the scales."),
                saidOf(hilda, "Hilda is said to be a fine baker."),
                told(ANA, "Hilda", ConversationRecollection.NAME, false),
                told(ANA, "Hilda deals straight with me.", ConversationRecollection.OPINION, false));

        TurnMemories middling = TurnMemories.select(recalled, SAM, nature(Level.MIDDLE, Level.MIDDLE), true);
        assertEquals(List.of("Ana says Hilda cheats at the scales.", "Hilda deals straight with me."),
                middling.hearsay().stream().map(ActorMemoryEntry::summary).toList(),
                "the newest thing said of a name, and its own view of a player, are both talk about a person");
        assertEquals(Optional.empty(), middling.heardOfThem());
        assertTrue(TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.MIDDLE), true).hearsay().isEmpty());

        assertEquals(Map.of(hilda, "Ana says Hilda cheats at the scales."),
                MemoryRequestHints.thoughtOfNamed(recalled, middling.names()), "the newest of what it was told and what it saw");
        assertEquals(Map.of(hilda, "Hilda deals straight with me."),
                MemoryRequestHints.thoughtOfNamed(recalled.subList(2, 4), middling.names()),
                "its own opinion of a player it can name stands under that name");
    }

    @Test
    void hearsayNamesAPlayerAndNothingIsWithheldBelowZero() {
        assertThrows(IllegalArgumentException.class, () -> new TurnMemories(List.of(), List.of(lived("Event.")), false, 0));
        assertThrows(IllegalArgumentException.class, () -> new TurnMemories(List.of(), List.of(), false, -1));
        List<ActorMemoryEntry> mutable = new ArrayList<>(List.of(lived("Event.")));
        TurnMemories own = TurnMemories.of(mutable);
        mutable.clear();
        assertEquals(1, own.remembered().size());
        assertThrows(UnsupportedOperationException.class, () -> own.remembered().clear());
    }

    @Test
    void itMayOwnToKnowingThoseItSaysNothingOfAndOnlyTheirNamesAreListed() {
        UUID bea = UUID.fromString("3c8f6a51-64f3-4f1b-9d0c-7a1d2a4b9e11");
        UUID cal = UUID.fromString("7f0b1c2d-3e4f-4a5b-8c6d-9e0f1a2b3c4d");
        ActorMemoryEntry anas = told(ANA, "Ana told me she sells wool at the well.", "trade", false);
        ActorMemoryEntry beas = told(bea, "The traveller told me where the vein of iron lies.", "places", false);
        ActorMemoryEntry cals = told(cal, "Cal told me in confidence that he owes the miller.", "personal", true);
        ActorMemoryEntry hilda = saidOf(NameKey.id("Hilda").orElseThrow(), "Hilda is said to cheat at the scales.");
        List<ActorMemoryEntry> recalled = List.of(anas, beas, cals, hilda,
                told(ANA, "Ana", ConversationRecollection.NAME, false), told(cal, " cal ", ConversationRecollection.NAME, false));

        TurnMemories discreet = TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.HIGH), true);
        assertEquals(List.of(), discreet.hearsay());
        assertEquals(List.of("Ana", "cal"), discreet.silentOf(), "those who gave it a name, by that name, newest first; "
                + "a nameless traveller and a view kept under a name alone are nobody to own to knowing");
        assertEquals(4, discreet.withheld(), "what it keeps back is counted as before");

        TurnMemories gossip = TurnMemories.select(recalled, SAM, nature(Level.VERY_HIGH, Level.MIDDLE), true);
        assertTrue(gossip.hearsay().contains(anas));
        assertEquals(List.of("cal"), gossip.silentOf(),
                "of one it tells something it need not be told that it knows them; the one whose secret it keeps is listed");

        TurnMemories payable = TurnMemories.select(recalled, SAM, nature(Level.LOW, Level.HIGH), true, "", false, Optional.empty(), TalkTariffs.plain());
        assertEquals(List.of(anas), payable.hearsay(), "trade is a subject it likes, so the wool is told");
        assertEquals(List.of(), payable.forPay(), "and a confidence is not for sale by one who keeps them");
        assertEquals(List.of("cal"), payable.silentOf());
        TurnMemories selling = TurnMemories.select(List.of(cals, told(cal, "Cal", ConversationRecollection.NAME, false),
                told(cal, "Cal told me he mends nets.", "personal", false)), SAM, nature(Level.LOW, Level.HIGH), true, "", false, Optional.empty(), TalkTariffs.plain());
        assertEquals(1, selling.forPay().size());
        assertEquals(List.of(), selling.silentOf(), "one it names with a price is already named");

        assertEquals(List.of(), TurnMemories.select(recalled, SAM, nature(Level.VERY_LOW, Level.HIGH), false).silentOf(),
                "with sharing switched off it speaks of no other player at all");
        assertEquals(List.of("cal"), TurnMemories.select(recalled, ANA, nature(Level.VERY_LOW, Level.HIGH), true).silentOf(),
                "the one it is speaking with is never among them");

        List<ActorMemoryEntry> many = new ArrayList<>();
        for (int index = 0; index < 2 * TurnMemories.MAX_SILENT_OF + 3; index++) {
            UUID player = new UUID(7, index);
            many.add(told(player, "Somebody told me thing " + index + ".", "other", false));
            many.add(told(player, index % 2 == 0 ? "Twin" : "Name" + index, ConversationRecollection.NAME, false));
        }
        List<String> listed = TurnMemories.select(many, SAM, nature(Level.VERY_LOW, Level.HIGH), true).silentOf();
        assertEquals(TurnMemories.MAX_SILENT_OF, listed.size(), "and no more names than a prompt has room for");
        assertEquals(1, listed.stream().filter("Twin"::equals).count(), "two who go by one name are one name to own to");
    }

    /** A nature in the middle of every scale but these two, that likes to talk about prices and animals. */
    private static PersonaTraits nature(Level gossip, Level discretion) {
        EnumMap<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.MIDDLE);
        }
        levels.put(Trait.GOSSIP, gossip);
        levels.put(Trait.DISCRETION, discretion);
        return new PersonaTraits(levels, "wry", List.of("prices and a good bargain", "animals"));
    }

    private ActorMemoryEntry told(UUID player, String text, String topic, boolean confidential) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(player),
                Optional.of(topic), confidential, java.util.Optional.empty());
    }

    /** A view of whoever goes by a name, as the memory writer stores one. */
    private ActorMemoryEntry saidOf(UUID nameId, String text) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(nameId),
                Optional.of(ConversationRecollection.REPUTE), false, java.util.Optional.empty());
    }

    private ActorMemoryEntry lived(String text) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), text, NOON);
    }

    private ActorMemoryEntry unattributed(String text) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON);
    }
}
