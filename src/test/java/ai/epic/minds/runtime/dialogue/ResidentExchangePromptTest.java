package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.memory.ResidentExchange;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks the request that has two residents talk and the reading of its reply: who it says they
 * are, that each is given only what was chosen for it, the hour and the weather when a body
 * could read them, that no identifier enters it, that it always fits one request, that what a
 * player did to one of them is marked as its own, that a trade is told from the bargain it is
 * given while every other request is unchanged by trades, that a secret one of them let slip is
 * kept as a secret by the other while a teller's own telling is not kept at all, and that a line
 * which speaks as software refuses the whole exchange.
 * Pure values; no model is asked, so nothing here shows what a model writes.
 */
final class ResidentExchangePromptTest {
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private static final VillagerMindContext GRETA = villager("Greta", "Shepherd", "female");
    private static final VillagerMindContext TOM = villager("Tom", "Guard", "male");

    @Test
    void heardMusicStaysWithItsOwnSpeakerAndTheCapturedSnapshotCannotBeMutated() {
        JsonObject music = new JsonObject();
        music.addProperty("song", "A Song");
        var first = new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), TurnMemories.NONE,
                Optional.empty(), Optional.of(music));
        music.addProperty("song", "Changed outside");
        first.heardMusic().orElseThrow().addProperty("song", "Changed accessor");
        var second = new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), TurnMemories.NONE,
                Optional.empty(), Optional.empty());
        var request = ResidentExchangePrompt.request(first, second, ResidentExchangePrompt.Occasion.PASSING);
        var input = JsonParser.parseString(request.input()).getAsJsonObject();
        assertEquals("A Song", input.getAsJsonObject("first")
                .getAsJsonObject("music_you_can_hear_and_may_remark_on").get("song").getAsString());
        assertFalse(input.getAsJsonObject("second").has("music_you_can_hear_and_may_remark_on"));
        assertTrue(request.instruction().contains("public sound, never a confidence"));
    }

    @Test
    void aTradeIsToldFromItsBargainAndNoOtherTalkHasOne() {
        ResidentExchangePrompt.Speaker greta = new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(),
                TurnMemories.NONE, Optional.empty(), Optional.empty());
        ResidentExchangePrompt.Speaker tom = new ResidentExchangePrompt.Speaker(TOM, Optional.empty(),
                TurnMemories.NONE, Optional.empty(), Optional.empty());
        ResidentExchangePrompt.Goods logs = new ResidentExchangePrompt.Goods("oak log", 2);
        ResidentExchangePrompt.Goods carrots = new ResidentExchangePrompt.Goods("carrot", 4);

        LanguageModelRequest struck = ResidentExchangePrompt.request(greta, tom, ResidentExchangePrompt.Occasion.TRADE,
                Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(false, logs, Optional.of(carrots), true,
                        false, 3, 5, 3)));
        JsonObject bargain = JsonParser.parseString(struck.input()).getAsJsonObject().getAsJsonObject("bargain");
        assertEquals("Tom", bargain.get("buyer").getAsString(), "the second came to buy");
        assertEquals("Greta", bargain.get("seller").getAsString());
        assertEquals("{\"count\":2,\"thing\":\"oak log\"}", bargain.get("buyer_came_for").toString());
        assertEquals(4, bargain.get("price_paid").getAsInt());
        assertEquals("carrot", bargain.get("paid_in").getAsString());
        assertTrue(bargain.get("outcome").getAsString().startsWith("struck"));
        assertEquals(5, bargain.get("seller_first_asked").getAsInt(), "the telling opens at the most the buyer would give");
        assertEquals(3, bargain.get("buyer_first_offered").getAsInt(), "and at the least the seller would take");
        assertEquals("a good deal of haggling", bargain.get("bargaining").getAsString());
        JsonObject atOnce = JsonParser.parseString(ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        false, logs, Optional.of(carrots), true, false, 3, 5, 1))).input()).getAsJsonObject()
                .getAsJsonObject("bargain");
        assertFalse(atOnce.has("seller_first_asked") || atOnce.has("buyer_first_offered"),
                "a bargain settled at once has no opening prices");
        JsonObject noRoom = JsonParser.parseString(ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        false, logs, Optional.of(new ResidentExchangePrompt.Goods("sweet berries", 1)), true, false, 1, 1,
                        3))).input()).getAsJsonObject().getAsJsonObject("bargain");
        assertEquals("settled at once", noRoom.get("bargaining").getAsString(),
                "with the floor and the ceiling both at the price there was nothing to haggle over, whatever the rounds");
        assertFalse(noRoom.has("seller_first_asked") || noRoom.has("buyer_first_offered"));
        assertTrue(struck.instruction().contains("as they meet to trade"));
        assertTrue(struck.instruction().contains("It ends as \"outcome\" says and in no other way"));
        assertFalse(struck.input().contains(GRETA.characterId().toString()) || struck.input().contains(TOM.actorId().toString()));

        JsonObject tooDear = JsonParser.parseString(ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        true, logs, Optional.of(new ResidentExchangePrompt.Goods("carrot", 2)), false, false, 3, 2, 1)))
                .input()).getAsJsonObject().getAsJsonObject("bargain");
        assertEquals("Greta", tooDear.get("buyer").getAsString());
        assertEquals("no deal: the seller asked more than the buyer would give", tooDear.get("outcome").getAsString());
        assertEquals(3, tooDear.get("seller_asked").getAsInt());
        assertEquals(2, tooDear.get("buyer_offered_at_most").getAsInt());
        assertFalse(tooDear.has("price_paid"), "nothing was paid");
        JsonObject short_ = JsonParser.parseString(ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        true, logs, Optional.of(new ResidentExchangePrompt.Goods("carrot", 2)), false, true, 3, 5, 1)))
                .input()).getAsJsonObject().getAsJsonObject("bargain");
        assertEquals("no deal: the buyer could not spare what the seller asked", short_.get("outcome").getAsString());
        assertEquals(2, short_.get("buyer_could_spare_at_most").getAsInt());
        JsonObject nothing = JsonParser.parseString(ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        true, logs, Optional.empty(), false, true, 3, 0, 1))).input()).getAsJsonObject()
                .getAsJsonObject("bargain");
        assertEquals("no deal: the buyer could spare nothing the seller would take for it",
                nothing.get("outcome").getAsString());
        assertFalse(nothing.has("paid_in") || nothing.has("seller_asked"), "no count of anything is given");
        assertEquals("no deal: the buyer would pay nothing like what the seller asked for it",
                JsonParser.parseString(ResidentExchangePrompt.request(greta, tom, ResidentExchangePrompt.Occasion.TRADE,
                        Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(true, logs, Optional.empty(),
                                false, false, 3, 0, 1))).input()).getAsJsonObject().getAsJsonObject("bargain")
                        .get("outcome").getAsString());

        LanguageModelRequest passing = ResidentExchangePrompt.request(greta, tom, ResidentExchangePrompt.Occasion.PASSING);
        assertFalse(passing.instruction().contains("This talk is a bargain")
                        || JsonParser.parseString(passing.input()).getAsJsonObject().has("bargain"),
                "a talk that is no trade reads as it did before trades had words");
        assertThrows(IllegalArgumentException.class, () -> ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.TRADE, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> ResidentExchangePrompt.request(greta, tom,
                ResidentExchangePrompt.Occasion.PASSING, Optional.empty(), Optional.of(new ResidentExchangePrompt.Bargain(
                        true, logs, Optional.of(carrots), true, false, 3, 5, 1))));
        assertThrows(IllegalArgumentException.class, () -> new ResidentExchangePrompt.Bargain(true, logs, Optional.empty(),
                true, false, 3, 5, 1), "struck and unpaid");
    }

    @Test
    void theRequestSaysWhoTheTwoAreAndGivesEachOnlyWhatWasChosenForIt() {
        ActorMemoryEntry ofTom = memory(GRETA, TOM.characterId(), "Tom told me the gate sticks.", false);
        ActorMemoryEntry wool = memory(GRETA, SAM, "Sam told me wool is dear this year.", false);
        ActorMemoryEntry hoard = memory(GRETA, SAM, "Sam told me in confidence where his hoard is.", true);
        TurnMemories hers = new TurnMemories(List.of(ofTom), List.of(wool, hoard), true, 0,
                Optional.of("Tom is steady and I like him."), true);
        TurnMemories his = new TurnMemories(List.of(), List.of(), false, 2);
        PersonaSheet sheet = new PersonaSheet("You talk fast and laugh at your own jokes.", List.of("lambs"), List.of("mud"),
                "You fear wolves.", "You wish for a bigger flock.", "You love the work.", "You think them dull.",
                "You were born on the hill.");

        LanguageModelRequest request = ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.of(sheet), hers, Optional.of("damp and a little out of sorts"), Optional.empty()),
                new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), his, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.HAND_OVER);

        assertEquals(GRETA.actorId(), request.actorId(), "charged to the first resident");
        assertEquals(LanguageModelRequest.Intent.RESIDENT_EXCHANGE, request.intent());
        assertEquals(ResidentExchangePrompt.OUTPUT_TOKENS, request.maxOutputTokens());
        assertTrue(request.context().isEmpty());
        String instruction = request.instruction();
        assertTrue(instruction.contains("have stopped to talk: Greta and Tom."));
        assertTrue(instruction.contains("Greta (\"first\"): Shepherd, female. " + PersonaTraits.of(GRETA.characterId()).nature()
                + " How they talk: You talk fast and laugh at your own jokes."));
        assertTrue(instruction.contains("Tom (\"second\"): Guard, male. " + PersonaTraits.of(TOM.characterId()).nature()));
        assertTrue(instruction.contains("as one hands the other something it needed"));
        assertTrue(instruction.contains("What everyone in your world knows:"), "the same primer a resident's role text has");
        JsonObject input = JsonParser.parseString(request.input()).getAsJsonObject();
        JsonObject first = input.getAsJsonObject("first");
        assertEquals("Tom told me the gate sticks.", first.getAsJsonArray("remembers").get(0).getAsString());
        assertEquals("Tom is steady and I like him.", first.get("thinks_of_the_other").getAsString());
        assertEquals("{\"known\":\"Sam told me wool is dear this year.\"}", first.getAsJsonArray("may_tell").get(0).toString());
        assertEquals("{\"known\":\"Sam told me in confidence where his hoard is.\",\"a_confidence_you_let_slip\":true}",
                first.getAsJsonArray("may_tell").get(1).toString());
        assertFalse(first.has("keeps_more_to_itself"));
        assertEquals("damp and a little out of sorts", first.get("mood").getAsString());
        JsonObject second = input.getAsJsonObject("second");
        assertEquals(0, second.getAsJsonArray("may_tell").size());
        assertTrue(second.get("keeps_more_to_itself").getAsBoolean());
        assertFalse(second.has("thinks_of_the_other"));
        assertFalse(second.has("mood"));
        assertFalse(input.has("now"), "nothing is said of the hour when nobody could read it");
        for (UUID id : List.of(GRETA.actorId(), GRETA.characterId(), TOM.actorId(), TOM.characterId(), SAM)) {
            assertFalse((instruction + request.input()).contains(id.toString()));
        }
        assertThrows(IllegalArgumentException.class, () -> ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), hers, Optional.empty(), Optional.empty()),
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), his, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.PASSING));
    }

    @Test
    void whatAPlayerDidToAVillagerIsMarkedAsItsOwnAndNotAsSomethingHeard() {
        ActorMemoryEntry struck = new ActorMemoryEntry(GRETA.actorId(), GRETA.characterId(),
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, NOON),
                "A stranger attacked me.", NOON, Optional.of(SAM), Optional.of("danger"), false, java.util.Optional.empty());
        ActorMemoryEntry said = memory(GRETA, SAM, "The traveller told me wool is dear this year.", false);

        LanguageModelRequest request = ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(),
                        new TurnMemories(List.of(), List.of(struck, said), true, 0), Optional.empty(), Optional.empty()),
                new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), TurnMemories.NONE, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.PASSING);

        JsonObject first = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonObject("first");
        assertEquals("{\"known\":\"A stranger attacked me.\",\"this_happened_to_them\":true}",
                first.getAsJsonArray("may_tell").get(0).toString());
        assertEquals("{\"known\":\"The traveller told me wool is dear this year.\"}",
                first.getAsJsonArray("may_tell").get(1).toString(), "what was only said to it carries no such mark");
        assertTrue(request.instruction().contains("A thing marked \"this_happened_to_them\" was done to that villager"));
    }

    @Test
    void aSceneTellsTheRequestTheHourAndTheWeatherAndComesOnlyFromABodyThatReadBoth() {
        TurnMemories none = TurnMemories.NONE;
        LanguageModelRequest request = ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), none, Optional.empty(), Optional.empty()),
                new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), none, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.PASSING, Optional.of(new ResidentExchangePrompt.Scene("morning", "rain")));

        assertTrue(request.input().startsWith("{\"now\":{\"time_of_day\":\"morning\",\"weather\":\"rain\"},\"first\":"));
        assertTrue(request.instruction().contains("\"now\", when \"input\" gives it, is the hour and the weather"));

        assertEquals(Optional.of(new ResidentExchangePrompt.Scene("night", "thunder")), ResidentExchangePrompt.Scene.of(
                JsonParser.parseString("{\"environment\":{\"time_of_day\":\"night\",\"weather\":\"thunder\"}}").getAsJsonObject()));
        for (String unread : List.of("{}", "{\"environment\":{\"unknown\":\"environment_unavailable\"}}",
                "{\"environment\":{\"time_of_day\":\"night\"}}", "{\"environment\":{\"time_of_day\":\"\",\"weather\":\"rain\"}}")) {
            assertEquals(Optional.empty(), ResidentExchangePrompt.Scene.of(JsonParser.parseString(unread).getAsJsonObject()), unread);
        }
        assertThrows(IllegalArgumentException.class, () -> new ResidentExchangePrompt.Scene("morning", " "));
    }

    @Test
    void eachSideIsBoundedAndTheWholeAlwaysFitsOneRequest() {
        List<ActorMemoryEntry> remembered = new ArrayList<>();
        List<ActorMemoryEntry> heard = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            remembered.add(memory(GRETA, TOM.characterId(), index + "r".repeat(319), false));
        }
        for (int index = 0; index < 6; index++) {
            heard.add(memory(GRETA, SAM, index + "h".repeat(319), false));
        }
        TurnMemories full = new TurnMemories(remembered, heard, true, 0);

        LanguageModelRequest request = ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), full, Optional.empty(), Optional.empty()),
                new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), full, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.PASSING);

        assertTrue(request.input().length() <= LanguageModelRequest.MAX_INPUT_CHARACTERS);
        JsonObject first = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonObject("first");
        assertEquals(ResidentExchangePrompt.MAX_REMEMBERED, first.getAsJsonArray("remembers").size());
        assertEquals(ResidentExchangePrompt.MAX_TELL, first.getAsJsonArray("may_tell").size());
        assertEquals(remembered.getFirst().summary(), first.getAsJsonArray("remembers").get(0).getAsString(), "newest first");
        assertTrue(first.get("keeps_more_to_itself").getAsBoolean(), "it knows more than it was given room to tell");

        List<ActorMemoryEntry> quoted = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            quoted.add(memory(GRETA, TOM.characterId(), "\"".repeat(320), false));
        }
        TurnMemories escaped = new TurnMemories(quoted, quoted.stream().map(entry -> memory(GRETA, SAM, entry.summary(),
                false)).toList(), true, 0);
        LanguageModelRequest tight = ResidentExchangePrompt.request(
                new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(), escaped, Optional.empty(), Optional.empty()),
                new ResidentExchangePrompt.Speaker(TOM, Optional.empty(), escaped, Optional.empty(), Optional.empty()),
                ResidentExchangePrompt.Occasion.PASSING);
        assertTrue(tight.input().length() <= LanguageModelRequest.MAX_INPUT_CHARACTERS,
                "text that doubles when escaped still fits, by giving up what is remembered before what is told");
        JsonObject squeezed = JsonParser.parseString(tight.input()).getAsJsonObject().getAsJsonObject("first");
        assertTrue(squeezed.getAsJsonArray("remembers").size() <= squeezed.getAsJsonArray("may_tell").size());
    }

    @Test
    void eachSideKeepsAViewOnlyOfSomebodyTheOtherNamedAndNeverOfEitherOfTheTwo() {
        ConversationRecollection.View ofOswin = new ConversationRecollection.View("Oswin",
                "Greta says Oswin stole from the storehouse, and I half believe it.");
        ConversationRecollection.View ofGreta = new ConversationRecollection.View("Greta", "Greta talks too much.");
        ConversationRecollection.View ofHilda = new ConversationRecollection.View("Hilda", "Hilda bakes well, they say.");
        ConversationRecollection gretas = new ConversationRecollection(List.of(), "", "", List.of(ofOswin, ofHilda));
        ConversationRecollection toms = new ConversationRecollection(List.of(), "", "", List.of(ofOswin, ofGreta));
        String exchange = new ResidentExchange(List.of(
                new ResidentExchange.Line(true, "Tom, that Oswin stole from the storehouse. Ana saw him."),
                new ResidentExchange.Line(false, "Did he now. Hilda bakes a fine loaf, at least.")), gretas, toms).toJson();

        ResidentExchange kept = ResidentExchangePrompt.accepted(exchange, "Greta", "Tom").orElseThrow();

        assertEquals(List.of(ofHilda), kept.first().views(), "Greta heard of Hilda from Tom; Oswin was her own tale");
        assertEquals(List.of(ofOswin), kept.second().views(), "Tom heard of Oswin from Greta, and holds no view of her here");
        assertEquals(List.of(), ResidentExchangePrompt.accepted(exchange).orElseThrow().second().views(),
                "with no names for the two, no view can be told from their own");
        assertTrue(ResidentExchangePrompt.request(new ResidentExchangePrompt.Speaker(GRETA, Optional.empty(),
                TurnMemories.NONE, Optional.empty(), Optional.empty()), new ResidentExchangePrompt.Speaker(TOM,
                Optional.empty(), TurnMemories.NONE, Optional.empty(), Optional.empty()), ResidentExchangePrompt.Occasion.PASSING)
                .instruction().contains("\"views\": what that villager now thinks of anyone else the other spoke of"));
    }

    @Test
    void whatOneLetSlipIsKeptAsAConfidenceItsOwnTellingIsNotKeptAndNoViewRestsOnIt() {
        // Greta cannot keep a secret, so what Sam told her in confidence was among what she passed on.
        List<ActorMemoryEntry> gretaPassedOn = List.of(
                memory(GRETA, SAM, "Sam told me in confidence that he hides his emeralds under the old oak by the well.", true),
                memory(GRETA, SAM, "Sam told me he means to buy a horse.", false));
        ConversationMemory theGate = new ConversationMemory("Tom told me the gate sticks.", "building", false);
        ConversationMemory theHorse = new ConversationMemory("Greta told me Sam means to buy a horse.", "people", false);
        ConversationRecollection.View ofSam = new ConversationRecollection.View("Sam",
                "Greta says Sam hoards emeralds, and I believe it.");
        ConversationRecollection gretas = new ConversationRecollection(List.of(
                new ConversationMemory("I told Tom that Sam hides his emeralds under the old oak.", "people", false), theGate),
                "Tom is steady.");
        ConversationRecollection toms = new ConversationRecollection(List.of(
                new ConversationMemory("Greta told me Sam hides his emeralds under the old oak by the well.", "people", false),
                theHorse), "Greta cannot hold her tongue.", "", List.of(ofSam));
        List<ResidentExchange.Line> spoken = List.of(
                new ResidentExchange.Line(true, "Tom, Sam hides his emeralds under the old oak by the well. He means to buy a horse."),
                new ResidentExchange.Line(false, "You should not tell me that. The gate sticks again."));
        String exchange = new ResidentExchange(spoken, gretas, toms).toJson();

        ResidentExchange kept = ResidentExchangePrompt.accepted(exchange, "Greta", "Tom", gretaPassedOn, List.of())
                .orElseThrow();

        assertEquals(List.of(theGate), kept.first().memories(),
                "what she told him herself is no memory of Tom: she holds it already, under Sam and with its mark");
        assertEquals(List.of(
                new ConversationMemory("Greta told me Sam hides his emeralds under the old oak by the well.", "people", true),
                theHorse), kept.second().memories(), "the secret keeps its mark whatever the reply said; plain news stays plain");
        assertEquals(List.of(), kept.second().views(), "and no view of Sam rests on it");
        ConversationRecollection onlyAView = new ConversationRecollection(List.of(), "", "", List.of(ofSam));
        assertEquals(List.of(), ResidentExchangePrompt.accepted(new ResidentExchange(spoken, gretas, onlyAView).toJson(),
                        "Greta", "Tom", gretaPassedOn, List.of()).orElseThrow().second().views(),
                "a view of somebody a confidence names is refused even when the reply kept no memory of it");

        ResidentExchange unguarded = ResidentExchangePrompt.accepted(exchange, "Greta", "Tom").orElseThrow();
        assertEquals(2, unguarded.first().memories().size(), "told nothing of what was passed on, the reply stands");
        assertFalse(unguarded.second().memories().getFirst().confidential());
        assertEquals(List.of(ofSam), unguarded.second().views());
    }

    @Test
    void acceptedRefusesAnExchangeWithASoftwareLineAndDropsSuchAMemoryOrOpinion() {
        ConversationRecollection hers = new ConversationRecollection(List.of(
                new ConversationMemory("Tom told me the gate sticks.", "building", false),
                new ConversationMemory("As an AI language model I recall nothing.", "other", false)), "Tom is steady.");
        ConversationRecollection his = new ConversationRecollection(List.of(), "As an AI model I hold no opinion.");
        List<ResidentExchange.Line> spoken = List.of(new ResidentExchange.Line(true, "Morning, Tom."),
                new ResidentExchange.Line(false, "Morning. The gate sticks again."));

        ResidentExchange kept = ResidentExchangePrompt.accepted(new ResidentExchange(spoken, hers, his).toJson()).orElseThrow();

        assertEquals(spoken, kept.lines());
        assertEquals(List.of(new ConversationMemory("Tom told me the gate sticks.", "building", false)), kept.first().memories());
        assertEquals("Tom is steady.", kept.first().opinion());
        assertEquals("", kept.second().opinion());
        assertTrue(ResidentExchangePrompt.accepted(new ResidentExchange(List.of(spoken.getFirst(),
                new ResidentExchange.Line(false, "As an AI language model, I cannot chat.")), hers, his).toJson()).isEmpty());
        assertTrue(ResidentExchangePrompt.accepted("Morning, Tom.").isEmpty());
        assertTrue(ResidentExchangePrompt.accepted("{\"lines\":[]}").isEmpty());
    }

    private static VillagerMindContext villager(String name, String trade, String gender) {
        return new VillagerMindContext(UUID.randomUUID(), UUID.randomUUID(), name, trade.toLowerCase(java.util.Locale.ROOT),
                gender, "184:129:149", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed", trade,
                List.of(), VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
    }

    private static ActorMemoryEntry memory(VillagerMindContext owner, UUID counterpart, String text, boolean confidential) {
        return new ActorMemoryEntry(owner.actorId(), owner.characterId(), new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(counterpart),
                Optional.of("other"), confidential, java.util.Optional.empty());
    }
}
