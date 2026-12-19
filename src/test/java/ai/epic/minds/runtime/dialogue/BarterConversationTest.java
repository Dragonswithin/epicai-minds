package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.minds.llm.ChatAdmissionLimits;
import ai.epic.minds.llm.ChatTransport;
import ai.epic.minds.llm.ClaudeSettings;
import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.review.ConversationEntry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Duration;
import java.util.ArrayList;
import ai.epic.minds.runtime.dialogue.DialoguePriceFreshnessTest.Fixture;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Replays a player's barter discussion through generation, publication, quote and merchant opening. */
final class BarterConversationTest {
    @Test
    void firstVisitsHideUnrequestedBidsWhileMixedTradeQuestionsKeepThem() {
        for (String input : List.of("I'm just visiting.", "This is my first visit here.",
                "I'm new here. What can I buy?", "This is my first time here, can you sell me bread?")) {
            var f = new Fixture();
            f.rabbitBarter();
            f.service.open(f.player, f.entity);
            f.ask(input);
            assertEquals(input.endsWith("?"), f.requests.getLast().context().contains("goods_prices"), input);
        }
    }

    @Test
    void splitSpokenTenderAndResultAreJudgedAndJournaledAsOneUtterance() {
        var protocol = new ClaudeSettings("claude-haiku-5-5", "unused-offline-key", ClaudeSettings.Effort.LOW, false,
                new ChatAdmissionLimits(1, 0, Duration.ofSeconds(5), Duration.ofSeconds(1)), 2048, 1024,
                Duration.ofSeconds(1), 65536).protocol();
        for (String detail : List.of("and I'll give you one rabbit.", "and I'll give you one rabbit for an extra emerald.")) {
            var f = new Fixture();
            f.rabbitBarter();
            var rows = new ArrayList<ConversationEntry>();
            f.service.recordConversations(rows::add);
            f.service.open(f.player, f.entity);
            f.ask("Would you take two bread for one rabbit?");
            var speech = JsonParser.parseString("""
                    {"action":"trade","text":"Hand me two bread","gives":[{"item":"rabbit","count":1}],
                     "asks":[{"item":"bread","count":2}]}
                    """).getAsJsonObject();
            speech.addProperty("detail", detail);
            var block = new JsonObject();
            block.addProperty("type", "text");
            block.addProperty("text", speech.toString());
            var blocks = new JsonArray();
            blocks.add(block);
            var response = JsonParser.parseString("""
                    {"type":"message","role":"assistant","stop_reason":"end_turn"}
                    """).getAsJsonObject();
            response.add("content", blocks);
            f.generated.complete(protocol.decode(f.requests.getLast(), new ChatTransport.Response(200,
                    "application/json", response.toString())));
            f.drain();
            boolean extra = detail.contains("emerald");
            String spoken = extra ? "I can offer 1 rabbit for 2 bread." : "Hand me two bread " + detail;
            assertEquals(List.of(spoken), f.sent);
            assertEquals("resident", rows.getLast().event());
            assertEquals(spoken, rows.getLast().text());
            assertEquals(extra ? "adjusted" : "model", rows.getLast().source());
            var bill = ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
            verify(f.owner).openMerchant(bill.capture());
            assertEquals(List.of(new ResidentActionPort.Stack("minecraft:rabbit", 1)), bill.getValue().residentGives());
            assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), bill.getValue().playerGives());
            f.ask("What did you say?");
            var history = JsonParser.parseString(f.requests.getLast().history().getLast().content()).getAsJsonObject();
            assertEquals(spoken, history.get("text").getAsString());
            assertFalse(history.has("detail"));
        }
    }

    @Test
    void openingSmallTalkLeavesUnrequestedBidsOutAndTheNextPriceQuestionGetsTheCurrentMarket() {
        var f = new Fixture();
        f.rabbitBarter();
        f.service.open(f.player, f.entity);
        f.ask("It's good to see a familiar face.");
        String greeting = f.requests.getLast().context();
        assertFalse(greeting.contains("goods_prices"), greeting);
        assertTrue(greeting.contains("\"trade\""));
        f.reply("Pull up a chair.");
        f.ask("What would you pay for bread?");
        assertTrue(f.requests.getLast().context().contains("goods_prices"));

        var mixed = new Fixture();
        mixed.rabbitBarter();
        mixed.service.open(mixed.player, mixed.entity);
        mixed.ask("Good morning! What would you pay for bread?");
        assertTrue(mixed.requests.getLast().context().contains("goods_prices"));
    }

    @Test
    void ordinaryOffersAndPurchaseQuestionsKeepThePlayersTenderOnTheSameSide() {
        for (String input : List.of("I'll give you bread for your rabbits.", "Would you take my bread for rabbits?",
                "Could I buy your rabbits with bread?")) {
            var f = new Fixture();
            f.rabbitBarter();
            f.ask(input);
            String context = f.requests.getFirst().context();
            assertTrue(context.contains("this_players_barter_inquiry"), input);
            f.reply("Rabbits won't get you bread from me.");
            assertTrue(f.sent.getFirst().contains("offering bread for rabbit"), input);
            verify(f.owner, never()).openMerchant(any());
        }
    }

    @Test
    void theDeliveredOfferKeepsNaturalWordingOnlyWhenItStatesTheEntireJudgedBill() {
        var bill = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("rabbit", 1)),
                List.of(new ProposedAction.Item("bread", 2)));
        for (String words : List.of("I'll give you a rabbit for two bread.", "Hand me two bread and I'll give you one rabbit.",
                "One rabbit from me for two bread from you.", "I'll give you one rabbit for two bread plus an emerald.")) {
            var f = new Fixture();
            f.rabbitBarter();
            f.ask("Would you take two bread for one rabbit?");
            f.reply(words, Optional.of(bill));
            assertEquals(words.contains("emerald") ? "I can offer 1 rabbit for 2 bread." : words, f.sent.getLast());
            var offer = ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
            verify(f.owner).openMerchant(offer.capture());
            assertEquals(List.of(new ResidentActionPort.Stack("minecraft:rabbit", 1)), offer.getValue().residentGives());
            assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), offer.getValue().playerGives());
        }
    }

    @Test
    void followUpQuantityAndCorrectionReachThePromptQuoteAndWindowOnTheRightSides() {
        var f = new Fixture();
        f.rabbitBarter();
        f.carried.put("minecraft:bread", 8);
        f.ask("I'll give you six bread for your rabbits.");
        f.reply("I'd rather keep my rabbits.");
        f.ask("How about eight?");
        assertTrue(f.requests.getLast().context().contains("\"player_quantity_offered\":8"));
        f.reply("I'd rather keep my rabbits.");
        f.ask("Actually, I meant the other way around.");
        String prompt = f.requests.getLast().context();
        assertTrue(prompt.contains("\"resident_quantity_requested\":8"));
        var corrected = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 8)),
                List.of(new ProposedAction.Item("rabbit", 1)));
        f.reply("I could spare three bread for two rabbits.", Optional.of(corrected));
        assertEquals("I can offer 8 bread for 1 rabbit.", f.sent.getLast());
        var bill = ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(bill.capture());
        verify(f.owner, atLeastOnce()).quote(f.actor, f.player, bill.getValue().residentGives(), bill.getValue().playerGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 8)), bill.getValue().residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:rabbit", 1)), bill.getValue().playerGives());
    }

    @Test
    void unclearTradeAsksOneQuestionAndUsesTheAnswerWithoutOpeningAnUnjudgedWindow() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask("Can we trade bread for rabbits?");
        f.reply("Of course.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("bread", 1)), List.of(new ProposedAction.Item("rabbit", 1)))));
        assertEquals("Which are you offering me, rabbit or bread?", f.sent.getLast());
        verify(f.owner, never()).openMerchant(any());
        f.ask("Bread.");
        assertTrue(f.requests.getLast().context().contains("\"player_offers\":\"minecraft:bread\""));
        f.reply("I'd rather keep my rabbits.");
        assertEquals("I'd rather keep my rabbits.", f.sent.getLast());
    }

    @Test
    void numberAloneClarifiesWhichLotChangedThenOnlyQuotesTheResolvedBill() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask("Would you take two bread for one rabbit?");
        f.reply("I'd rather keep my rabbit.");
        f.ask("How about three?");
        f.reply("I can show you the offer.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 3)), List.of(new ProposedAction.Item("bread", 2)))));
        assertEquals("Which amount did you want to change, the bread or the rabbit?", f.sent.getLast());
        verify(f.owner, never()).quote(any(), any(), any(), any());
        verify(f.owner, never()).openMerchant(any());
        f.ask("The bread.");
        String context = f.requests.getLast().context();
        assertTrue(context.contains("\"player_quantity_offered\":3") && context.contains("\"resident_quantity_requested\":1"));
        f.reply("I can trade one rabbit for three bread.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 1)), List.of(new ProposedAction.Item("bread", 3)))));
        assertEquals("I can trade one rabbit for three bread.", f.sent.getLast());
        var recipe = ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(recipe.capture());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:rabbit", 1)), recipe.getValue().residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 3)), recipe.getValue().playerGives());
        verify(f.owner, never()).submit(any());
    }

    @Test
    void residentCanAskForAnUnspecifiedQuantityInItsOwnWordsAndUseTheAnswer() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask("Would you trade my bread for one rabbit?");
        String question = "How much bread did you have in mind?";
        f.reply(question);
        assertEquals(question, f.sent.getLast());
        verify(f.owner, never()).openMerchant(any());
        f.ask("Three.");
        assertTrue(f.requests.getLast().context().contains("\"player_quantity_offered\":3"));
        f.reply("I could spare one rabbit for three bread.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 1)), List.of(new ProposedAction.Item("bread", 3)))));
        assertEquals("I could spare one rabbit for three bread.", f.sent.getLast());
        verify(f.owner).openMerchant(any());
    }

    @Test
    void ownerCounterpriceIsSpokenAtOnceAndCanBeDiscussedOnTheNextTurn() {
        var f = new Fixture();
        f.rabbitBarter();
        when(f.owner.quote(any(), any(), any(), any())).thenReturn(Optional.of(new ResidentActionPort.Quote(false,
                "price_too_low", List.of(new ResidentActionPort.Stack("minecraft:bread", 3)), List.of())));
        f.ask("Would you take two bread for one rabbit?");
        var proposed = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("rabbit", 1)),
                List.of(new ProposedAction.Item("bread", 2)));
        f.reply("I'll give you one rabbit for two bread.", Optional.of(proposed));
        // The refused bill is answered with the owner's counter-price in the resident's own line, and the
        // same terms reach its next prompt so it can discuss them.
        assertEquals(List.of("I can't do that, but 1 rabbit would cost you 3 bread."), f.sent);
        assertTrue(f.tradeNotices.getLast().contains("1 rabbit would cost 3 bread"));
        verify(f.owner, never()).openMerchant(any());
        f.ask("How about three bread?");
        String context = f.requests.getLast().context();
        assertTrue(context.contains("1 rabbit would cost 3 bread"));
        assertTrue(context.contains("\"player_quantity_offered\":3"));
        f.reply("I'd rather keep my rabbit.");
        verify(f.owner, never()).submit(any());
    }

    @Test
    void lateListenerCannotPutTheEarlierPrivateBarterIntoTheNextRequestByEitherRoute() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask("I'll give you six bread for your rabbits.");
        f.reply("I'd rather keep my rabbits.");
        f.listeners = List.of(UUID.randomUUID());
        f.ask("Actually, I meant the other way around.");
        var prompt = f.requests.getLast();
        assertFalse(prompt.context().contains("this_players_barter_inquiry"));
        assertTrue(prompt.history().isEmpty());
        f.reply("What did you have in mind?");
        verify(f.owner, never()).openMerchant(any());
    }
}
