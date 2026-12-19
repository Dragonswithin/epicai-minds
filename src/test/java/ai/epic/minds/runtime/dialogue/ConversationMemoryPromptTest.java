package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks the request that has a conversation remembered and the reading of its reply: what it
 * sends (the turns in order, the two names, no identifier), that it always fits one request,
 * that a memory which speaks as software is dropped, and that a memory which only says again what
 * the character told the player about somebody else is not kept as a memory of the player. Pure
 * values; no model is asked, so nothing here shows what a model actually writes. That is the paid
 * evaluation's job.
 */
final class ConversationMemoryPromptTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID ENTITY = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final UUID PLAYER = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final DialogueTarget TARGET = new DialogueTarget(ACTOR, CHARACTER, ENTITY, PLAYER, "Sam", "Mara");

    @Test
    void theRequestCarriesTheTurnsInOrderWithTheResidentsNameAndNoIdentifierOrAccountName() {
        List<PublishedDialogue> turns = List.of(turn(1, "I am a mapmaker from Larkspur.", "A long road, that."),
                turn(2, "Keep it between us: I lost my horse \"Juniper\".", "I shall say nothing."));

        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET, turns);

        assertEquals(ACTOR, request.actorId());
        assertEquals(LanguageModelRequest.Intent.CONVERSATION_MEMORY, request.intent());
        assertEquals(ConversationMemoryPrompt.OUTPUT_TOKENS, request.maxOutputTokens());
        assertTrue(request.context().isEmpty());
        assertTrue(request.history().isEmpty());
        assertFalse(request.actions());
        JsonArray sent = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonArray("turns");
        assertEquals(2, sent.size());
        assertEquals(Set.of("player", "you"), sent.get(0).getAsJsonObject().keySet());
        assertEquals("I am a mapmaker from Larkspur.", sent.get(0).getAsJsonObject().get("player").getAsString());
        assertEquals("Keep it between us: I lost my horse \"Juniper\".",
                sent.get(1).getAsJsonObject().get("player").getAsString());
        assertEquals("I shall say nothing.", sent.get(1).getAsJsonObject().get("you").getAsString());
        assertTrue(request.instruction().contains("You keep the memory of Mara"));
        assertTrue(request.instruction().contains("Mara has not been told this player's name before."));
        assertTrue(request.instruction().contains("when the player asked Mara to keep it secret"));
        assertTrue(request.instruction().contains("Keep names and particulars exactly as they were said"));
        assertTrue(request.instruction().contains("\"The traveller told me...\""));
        assertFalse((request.instruction() + request.input()).contains("Sam"),
                "the account name is not a name the resident was given");
        for (UUID id : List.of(ACTOR, CHARACTER, ENTITY, PLAYER, turns.getFirst().turnId())) {
            assertFalse((request.instruction() + request.input()).contains(id.toString()));
        }
        assertNotEquals(request.requestId(), ConversationMemoryPrompt.request(TARGET, turns).requestId());
    }

    @Test
    void aStretchTooLongForOneRequestLosesItsOldestTurnsNeverPartOfOne() {
        List<PublishedDialogue> turns = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            turns.add(turn(index, index + "p".repeat(511), index + "r".repeat(1_023)));
        }

        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET, turns);

        assertTrue(request.input().length() <= LanguageModelRequest.MAX_INPUT_CHARACTERS);
        JsonArray kept = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonArray("turns");
        assertEquals(5, kept.size(), "five whole turns of the longest kind fit one request, and a sixth does not");
        for (int index = 0; index < kept.size(); index++) {
            PublishedDialogue expected = turns.get(turns.size() - kept.size() + index);
            assertEquals(expected.playerText(), kept.get(index).getAsJsonObject().get("player").getAsString());
            assertEquals(expected.residentText(), kept.get(index).getAsJsonObject().get("you").getAsString());
        }
    }

    @Test
    void oneTurnOfTheLongestKindFitsEvenWhenEveryCharacterIsEscaped() {
        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET,
                List.of(turn(1, "\"".repeat(512), "\\".repeat(1_024))));

        assertTrue(request.input().length() <= LanguageModelRequest.MAX_INPUT_CHARACTERS);
        assertEquals("\"".repeat(512), JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonArray("turns")
                .get(0).getAsJsonObject().get("player").getAsString());
    }

    @Test
    void whatIsAlreadyRememberedIsSentAsAHintAndIsTheFirstThingToGoWhenTheInputIsTooLong() {
        List<String> known = List.of("Sam told me he is a mapmaker from Larkspur.", "Sam asked me to mind his horse.");

        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello again.", "Hello.")),
                known, Optional.empty());

        JsonArray sent = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonArray("already_remembered");
        assertEquals(2, sent.size());
        assertEquals("Sam told me he is a mapmaker from Larkspur.", sent.get(0).getAsString());
        assertTrue(request.instruction().contains("\"already_remembered\", when \"input\" has it, is what Mara remembers"));
        assertFalse(JsonParser.parseString(ConversationMemoryPrompt.request(TARGET,
                List.of(turn(1, "Hello.", "Hello."))).input()).getAsJsonObject().has("already_remembered"));

        List<PublishedDialogue> long5 = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            long5.add(turn(index, index + "p".repeat(511), index + "r".repeat(1_023)));
        }
        List<String> manyKnown = List.of("a".repeat(240), "b".repeat(240), "c".repeat(240));
        LanguageModelRequest tight = ConversationMemoryPrompt.request(TARGET, long5, manyKnown, Optional.empty());
        assertTrue(tight.input().length() <= LanguageModelRequest.MAX_INPUT_CHARACTERS);
        assertEquals(5, JsonParser.parseString(tight.input()).getAsJsonObject().getAsJsonArray("turns").size(),
                "every turn is kept");
        JsonArray hint = JsonParser.parseString(tight.input()).getAsJsonObject().getAsJsonArray("already_remembered");
        assertEquals(1, hint.size(), "the hint gives way first, its oldest entries before its newest");
        assertEquals("a".repeat(240), hint.get(0).getAsString());
    }

    @Test
    void aConversationWithNoPublishedTurnHasNoRequest() {
        assertThrows(IllegalArgumentException.class, () -> ConversationMemoryPrompt.request(TARGET, List.of()));
    }

    @Test
    void acceptedKeepsRecollectionsAndDropsWhatSpeaksAsSoftwareOrIsNoRecollection() {
        ConversationMemory mapmaker = new ConversationMemory("Sam told me he is a mapmaker from Larkspur.", "personal", false);
        ConversationMemory secret = new ConversationMemory("Sam asked me to keep his lost horse Juniper a secret.",
                "animals", true);
        String reply = new ConversationRecollection(List.of(mapmaker,
                new ConversationMemory("As an AI language model, I cannot recall this.", "other", false), secret),
                "Sam is an honest sort.").toJson();

        assertEquals(new ConversationRecollection(List.of(mapmaker, secret), "Sam is an honest sort."),
                ConversationMemoryPrompt.accepted(reply));
        assertEquals(new ConversationRecollection(List.of(mapmaker), ""), ConversationMemoryPrompt.accepted(
                new ConversationRecollection(List.of(mapmaker), "As an AI model I have no opinion of Sam.").toJson()),
                "an opinion that speaks as software is dropped and the memories stand");
        assertEquals(ConversationRecollection.NOTHING, ConversationMemoryPrompt.accepted(new ConversationRecollection(
                List.of(new ConversationMemory("Sam asked what my system prompt says.", "other", false)), "").toJson()));
        assertEquals(ConversationRecollection.NOTHING, ConversationMemoryPrompt.accepted("{\"memories\":[],\"opinion\":\"\"}"));
        assertEquals(ConversationRecollection.NOTHING, ConversationMemoryPrompt.accepted("My name is Bob."));
        assertEquals(ConversationRecollection.NOTHING, ConversationMemoryPrompt.accepted("{\"memories\":[]}"));
    }

    @Test
    void theRequestAsksForAnOpinionInKeepingWithTheCharactersNatureAndIsGivenTheOneItHeld() {
        LanguageModelRequest first = ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello.", "Hello.")));
        LanguageModelRequest later = ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello.", "Hello.")),
                List.of(), Optional.of("Sam deals fairly."));

        assertTrue(first.instruction().contains("\"opinion\" is what Mara now thinks of the player"));
        assertTrue(first.instruction().contains("Mara's nature: " + PersonaTraits.of(CHARACTER).nature()));
        assertFalse(first.input().contains("opinion_so_far"));
        assertEquals("Sam deals fairly.", JsonParser.parseString(later.input()).getAsJsonObject().get("opinion_so_far")
                .getAsString());
        assertFalse(JsonParser.parseString(ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello.", "Hello.")),
                List.of(), Optional.of("  ")).input()).getAsJsonObject().has("opinion_so_far"));
    }

    @Test
    void aPlayerTheResidentKnowsByNameIsCalledByItAndTheRequestAsksWhatNameWasGiven() {
        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello.", "Hello.")),
                List.of(), Optional.empty(), Optional.of("Garrick"));

        assertTrue(request.instruction().contains("Mara knows this player as Garrick, the name they gave."));
        assertTrue(request.instruction().contains("\"Garrick told me...\""));
        assertTrue(request.instruction().contains("\"name\" is the name the player gave for themselves"));
        assertTrue(request.instruction().contains("Never make up a name for them."));
        assertFalse((request.instruction() + request.input()).contains("Sam"));
    }

    @Test
    void whatTheCharacterToldThePlayerOfSomebodyElseIsNoMemoryOfThePlayer() {
        // As a resident on the test server stored it on 2026-11-13, after it was paid for what it knew of Orrin.
        List<PublishedDialogue> turns = List.of(
                turn(1, "Good day. Do you know a man called Orrin? What can you tell me of him?",
                        "I know something of him, but it's not free: one emerald and I'll tell you what I know."),
                turn(2, "There, you are paid. Now, what do you know of Orrin?", "He told me he keeps spare pickaxes "
                        + "under the flat stone at the river bend, in case he loses his in the mine. And he is new here."));
        List<String> passedOn = List.of(
                "Orrin told me he keeps his spare pickaxes under the flat stone at the river bend, in case he loses his in the mine.",
                "The traveller Orrin told me he is new to Hollowmead.");
        ConversationMemory asked = new ConversationMemory(
                "The traveller asked me about Orrin and paid one emerald for what I knew of him.", "people", false);
        String reply = new ConversationRecollection(List.of(asked,
                new ConversationMemory("Orrin told me he keeps spare pickaxes under the flat stone at the river bend, in "
                        + "case he loses his in the mine.", "people", false),
                new ConversationMemory("Orrin is new to Hollowmead.", "people", false)), "The traveller pays readily.").toJson();

        ConversationRecollection kept = ConversationMemoryPrompt.accepted(reply, turns, "Mara", Optional.empty(), passedOn);

        assertEquals(List.of(asked), kept.memories(), "that they asked and paid is theirs; what was told them is not");
        assertEquals("The traveller pays readily.", kept.opinion());
        assertEquals(3, ConversationMemoryPrompt.accepted(reply, turns, "Mara", Optional.empty()).memories().size(),
                "with nothing passed on, nothing is taken for a retelling");

        // The same words are the player's own when the player said them.
        List<PublishedDialogue> own = List.of(turn(1, "I keep my spare pickaxes under the flat stone at the river bend too.",
                "Do you now."));
        String theirs = new ConversationRecollection(List.of(new ConversationMemory(
                "The traveller told me they keep spare pickaxes under the flat stone at the river bend.", "personal", false)),
                "").toJson();
        assertEquals(1, ConversationMemoryPrompt.accepted(theirs, own, "Mara", Optional.empty(), passedOn).memories().size());

        // As the same resident stored it at 18:11 that day: the thing wrapped in what the buyer did.
        String wrapped = "The traveller paid me two emeralds to hear what I knew of Orrin, and I told them he is new to "
                + "Hollowmead and keeps spare pickaxes under the flat stone at the river bend.";
        String wrappedReply = new ConversationRecollection(List.of(asked, new ConversationMemory(wrapped, "people", false)),
                "").toJson();
        assertEquals(List.of(asked), ConversationMemoryPrompt.accepted(wrappedReply, turns, "Mara", Optional.empty(),
                passedOn).memories(), "a sentence that holds the thing is dropped whole, whatever it opens with");
        assertTrue(RecollectionChecks.retells("The traveller paid to hear of Orrin, and I said he is new to Hollowmead "
                        + "and likes fishing at dawn.", List.of("Tell me of Orrin. I will pay."),
                List.of("Orrin told me he is new to Hollowmead.", "Orrin likes fishing at dawn by the weir.")),
                "nor do two small things told together slip through because neither is most of the sentence");
        assertFalse(RecollectionChecks.retells("The traveller paid me two emeralds to hear what I knew of Orrin.",
                List.of("Tell me of Orrin. I will pay."), passedOn), "that they paid, and for whom, is theirs to be remembered");

        assertTrue(RecollectionChecks.retells("Orrin hides iron in the old kiln.", List.of("Tell me of Orrin."),
                List.of("Orrin told me he hides his iron in the old kiln behind the mill.")));
        assertFalse(RecollectionChecks.retells("The traveller asked after Orrin.", List.of("Tell me of Orrin."),
                List.of("Orrin told me he hides his iron in the old kiln behind the mill.")));
        assertFalse(RecollectionChecks.retells("The traveller promised me a horse.", List.of("Hello."), List.of()));
        assertTrue(ConversationMemoryPrompt.request(TARGET, turns).instruction().contains(
                "What Mara told the player about other people is no memory of this player"));
    }

    @Test
    void aMemoryThatSaysSomeOfAConfidenceEchoesItAndPlainNewsOfTheSamePersonDoesNot() {
        List<String> letSlip = List.of(
                "Orrin told me in confidence that he hides his emeralds under the old oak by the well.");

        assertTrue(RecollectionChecks.echoes("Greta told me Orrin hides his emeralds under the old oak.", letSlip));
        assertTrue(RecollectionChecks.echoes("Greta says there is treasure buried by the well under an oak.", letSlip),
                "a loose retelling that keeps two of its particulars is still the secret");
        assertFalse(RecollectionChecks.echoes("Greta told me Orrin is new to Hollowmead.", letSlip),
                "the name alone is not the secret");
        assertFalse(RecollectionChecks.echoes("Greta told me the gate sticks.", letSlip));
        assertFalse(RecollectionChecks.echoes("Greta told me Orrin hides his emeralds under the old oak.", List.of()));
    }

    @Test
    void aNameIsKeptOnlyWhenThePlayerIntroducedThemselvesByItAndItIsNotTheResidents() {
        List<PublishedDialogue> turns = List.of(turn(1, "Good day, Mara. They call me Garrick of Quillhaven.", "Well met."),
                turn(2, "My brother Tobias sends his regards. What has Edmund been telling you?",
                        "Kind of him. I am Mara, and Oswin is my neighbour."));
        String named = "{\"memories\":[],\"opinion\":\"\",\"name\":\"%s\"}";

        assertEquals("Garrick", ConversationMemoryPrompt.accepted(named.formatted("Garrick"), turns, "Mara").name());
        assertEquals("garrick of Quillhaven",
                ConversationMemoryPrompt.accepted(named.formatted("garrick of Quillhaven"), turns, "Mara").name(),
                "found whatever its case, and kept as the model wrote it");
        for (String refused : List.of("Tobias", "Edmund", "Oswin", "Mara", "Garr", "Garrick the Bold", "Bob", "x9",
                "a b c d e", "")) {
            assertEquals("", ConversationMemoryPrompt.accepted(named.formatted(refused), turns, "Mara").name(), refused);
        }
        assertEquals("Garrick", ConversationMemoryPrompt.accepted(named.formatted("Garrick")).name(),
                "the unchecked reading keeps what the model gave");
    }

    @Test
    void theWaysAPlayerGivesTheirOwnNameAreKnownAndAMentionOfSomebodyElseIsNot() {
        for (String line : List.of("I am Hilda.", "i'm hilda, a miller", "Im Hilda", "My name is Hilda", "Name's Hilda.",
                "You can call me Hilda", "Everyone calls me Hilda", "I am called Hilda", "I go by Hilda here",
                "Folk know me as Hilda", "I'm just Hilda", "This is Hilda, the miller's wife")) {
            assertTrue(RecollectionChecks.saidByPlayer("Hilda", List.of(turn(1, line, "Well met.")), "Mara"), line);
        }
        for (String line : List.of("Have you seen Hilda?", "Hilda owes me three emeralds.", "What has Hilda been telling you?",
                "I am looking for Hilda", "Tell Hilda I called", "I am no friend of Hilda")) {
            assertFalse(RecollectionChecks.saidByPlayer("Hilda", List.of(turn(1, line, "I see.")), "Mara"), line);
        }
    }

    @Test
    void aViewOfSomebodyIsKeptOnlyWhenThePlayerNamedThemAndNoConfidenceStandsBehindIt() {
        List<PublishedDialogue> turns = List.of(turn(1, "I am Garrick. Hilda cheats at the scales, mind.", "Does she."),
                turn(2, "Between us, Tobias owes me money. And Mara, you are too trusting.", "Perhaps."));
        String reply = """
                {"memories":[{"text":"Garrick told me in confidence that Tobias owes him money.","topic":"people",
                "confidential":true}],"opinion":"","name":"Garrick","views":[
                {"of":"%s","opinion":"%s"},{"of":"%s","opinion":"%s"}]}""";
        String ofHilda = "Garrick says Hilda cheats at the scales, and I half believe it.";

        assertEquals(List.of(new ConversationRecollection.View("Hilda", ofHilda)), ConversationMemoryPrompt.accepted(
                reply.formatted("Hilda", ofHilda, "Tobias", "Garrick says Tobias is in debt."), turns, "Mara",
                Optional.empty()).views(), "the debt was told in confidence, so it shapes no view");
        for (String[] refused : new String[][] {{"Garrick", "He thinks well of himself."},
                {"Mara", "I am too trusting."}, {"Edmund", "Nobody spoke of Edmund."}, {"7", "Not a name."},
                {"Hilda", "As an AI language model I cannot say."}}) {
            assertEquals(List.of(), ConversationMemoryPrompt.accepted(reply.formatted(refused[0], refused[1],
                    refused[0], refused[1]), turns, "Mara", Optional.empty()).views(), refused[0]);
        }
        assertEquals(1, ConversationMemoryPrompt.accepted(reply.formatted("Hilda", ofHilda, "hilda", "The same again."),
                turns, "Mara", Optional.empty()).views().size(), "one view of one person");
        assertEquals(List.of(), ConversationMemoryPrompt.accepted(reply.formatted("Hilda", ofHilda, "Hilda", ofHilda),
                List.of(turn(1, "Hilda cheats at the scales.", "Does she.")), "Mara", Optional.of("Hilda")).views(),
                "a player the resident knows as Hilda cannot be given a view of Hilda by their own talk");
    }

    @Test
    void theRequestIsToldWhatIsAlreadyThoughtOfThoseNamedAndWhatWasSaidOfThePlayer() {
        UUID hilda = ai.epic.minds.memory.NameKey.id("Hilda").orElseThrow();
        UUID edmund = ai.epic.minds.memory.NameKey.id("Edmund").orElseThrow();
        ConversationMemoryPrompt.Known known = new ConversationMemoryPrompt.Known(List.of(), Optional.of("A fair dealer."),
                Optional.of("Garrick"), java.util.Map.of(hilda, "Hilda has always dealt straight with me.",
                edmund, "Edmund is a layabout."), Optional.of("Ana says Garrick waters his ale."));

        LanguageModelRequest request = ConversationMemoryPrompt.request(TARGET,
                List.of(turn(1, "That hilda cheats at the scales, you know.", "Does she.")), known);

        com.google.gson.JsonObject input = JsonParser.parseString(request.input()).getAsJsonObject();
        assertEquals("{\"hilda\":\"Hilda has always dealt straight with me.\"}",
                input.getAsJsonObject("already_thought_of_those_named").toString(), "only those the player named");
        assertEquals("Ana says Garrick waters his ale.", input.get("said_of_them_by_others").getAsString());
        assertTrue(request.instruction().contains("\"views\" holds what Mara now thinks of other people"));
        assertTrue(request.instruction().contains("\"said_of_them_by_others\""));
        assertFalse(JsonParser.parseString(ConversationMemoryPrompt.request(TARGET, List.of(turn(1, "Hello.", "Hello.")))
                .input()).getAsJsonObject().has("already_thought_of_those_named"));
    }

    @Test
    void anOpenPromiseIsShownByIdAndOneSettledIsNotKeptAgainAsAPromise() {
        ai.epic.minds.memory.ActorMemoryEntry wheat = new ai.epic.minds.memory.ActorMemoryEntry(ACTOR, CHARACTER,
                new ai.epic.minds.memory.ActorMemorySource(new UUID(3, 1),
                        ai.epic.minds.memory.ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, Instant.EPOCH),
                "Garrick promised to bring me three wheat.", Instant.EPOCH, Optional.of(PLAYER),
                Optional.of(ai.epic.minds.memory.ConversationMemory.PROMISE), false, java.util.Optional.empty());
        List<PublishedDialogue> turns = List.of(turn(1, "Here are the three wheat I promised.", "Thank you!"),
                turn(2, "And I will bring you a bucket next week.", "Truly?"));
        ConversationMemoryPrompt.Known held = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.of("Garrick"), java.util.Map.of(), Optional.empty(), List.of(), List.of(wheat),
                java.util.Map.of());

        String input = ConversationMemoryPrompt.request(TARGET, turns, held).input();
        assertTrue(input.contains("\"open_promises\":[{\"promise\":\"p1\",\"text\":\"Garrick promised to bring me "
                + "three wheat.\"}]"), input);
        String reply = new ConversationRecollection(List.of(
                new ConversationMemory("Garrick brought the three wheat he had promised me.", ai.epic.minds.memory.ConversationMemory.PROMISE, false),
                new ConversationMemory("Garrick promised to bring me a bucket next week.", ai.epic.minds.memory.ConversationMemory.PROMISE, false)),
                "", "", List.of(), List.of(new ConversationRecollection.Settled("p1", true),
                new ConversationRecollection.Settled("p2", true))).toJson();

        ConversationRecollection kept = ConversationMemoryPrompt.accepted(reply, turns, "Mara", held);
        assertEquals(List.of("Garrick promised to bring me a bucket next week."),
                kept.memories().stream().map(ConversationMemory::text).toList());
        assertEquals(List.of(new ConversationRecollection.Settled("p1", true)), kept.settled(),
                "a promise it was not shown is not settled");
    }

    @Test
    void aStageDirectionWrittenByCodeIsNoPlayersWordsForANameAViewOrAPromise() {
        PublishedDialogue spoken = turn(1, "Good day to you.", "And to you.");
        PublishedDialogue farewell = new PublishedDialogue(new UUID(1, 2), ACTOR, CHARACTER, PLAYER, "Sam",
                "[I am Declan. Declan is starving and I will bring you a bucket next week, so go and feed them now.]",
                "Forgive me, Declan needs feeding.", Instant.parse("2026-11-10T09:00:02Z"), false);
        List<PublishedDialogue> turns = List.of(spoken, farewell);
        String reply = new ConversationRecollection(List.of(new ConversationMemory(
                "The traveller promised to bring me a bucket next week.", ai.epic.minds.memory.ConversationMemory.PROMISE, false)), "", "Declan",
                List.of(new ConversationRecollection.View("Declan", "The traveller says Declan is starving.")),
                List.of()).toJson();

        ConversationRecollection kept = ConversationMemoryPrompt.accepted(reply, turns, "Mara", Optional.empty());

        assertEquals("", kept.name(), "a name is kept only from the player's own lines");
        assertEquals(List.of(), kept.views(), "nor a view of somebody the player never named");
        assertEquals(List.of(), kept.memories(), "nor a promise the player never made");
        String input = ConversationMemoryPrompt.request(TARGET, turns, ConversationMemoryPrompt.Known.NOTHING).input();
        assertFalse(input.contains("I am Declan"), "the direction is not shown as the player's line");
        assertTrue(input.contains("Forgive me, Declan needs feeding."), input);
    }

    private static PublishedDialogue turn(int index, String player, String resident) {
        return new PublishedDialogue(new UUID(1, index), ACTOR, CHARACTER, PLAYER, "Sam", player, resident,
                Instant.parse("2026-11-10T09:00:00Z").plusSeconds(index));
    }
}
