package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Checks stock, barter and merchant proposals using a deferred, provider-free dialogue fixture. */
final class DialoguePriceFreshnessTest {
    private static final String ASK_ADA = "Please offer me 39 spruce logs from what you carry for one emerald at your current price. I want to see the trade.";
    private static final String ADA_REPLY = "Spruce logs are one emerald each, not one for the lot. For 39 logs that's 39 emeralds, and I'll show you the offer now.";

    @Test
    void unpricedSpokenStockRequiresTheActualGoodsAndTheResidentsCurrentSpareCount() {
        for (int spare : List.of(0, 1, 2)) {
            Fixture f = new Fixture();
            f.ada();
            f.carried.put("minecraft:rabbit", 3);
            var rabbit = new ResidentActionPort.Terms("minecraft:rabbit", 5, 1, 2);
            var buys = List.of(new ResidentActionPort.Terms("minecraft:bread", 1, 1, 1));
            when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(
                    new ResidentActionPort.Prices("minecraft:emerald", 0,
                            spare == 0 ? List.of() : List.of(rabbit), buys)));
            var turn = f.ask("What can you offer me?");
            if (spare == 1) {
                when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(
                        new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(
                                new ResidentActionPort.Terms("minecraft:rabbit", 5, 1, 1)), buys)));
            }
            String words = "I've got two rabbits to trade.";
            f.reply(words);
            if (spare == 2) {
                assertEquals(List.of(words), f.sent);
            } else {
                assertEquals(List.of("I can't offer that from what I have to spare."), f.sent);
                assertTrue(turn.join().receipt().isPresent());
            }
            verify(f.owner, never()).openMerchant(any());
            verify(f.owner, never()).prepareApproval(any());
        }
    }

    @Test
    void aStockQuestionChecksTheNamedGoodsWhileAnOrdinaryPossessionAnswerDoesNotClaimASale() {
        for (boolean trading : List.of(false, true)) {
            Fixture f = new Fixture();
            f.ada();
            f.carried.put("minecraft:rabbit", 3);
            var turn = f.ask(trading ? "What do you have to trade?" : "What are you carrying?");
            f.reply("I've got three rabbits.");
            if (trading) {
                assertEquals(List.of("I can't offer that from what I have to spare."), f.sent);
                assertTrue(turn.join().receipt().isPresent());
            } else {
                assertEquals(List.of("I've got three rabbits."), f.sent);
            }
            verify(f.owner, never()).openMerchant(any());
        }
    }

    private static final String ZOE_BARTER = "I would love to trade rabbits for some bread I have if that works for you.";

    @Test
    void zoesWrongWayReplyClarifiesThePlayersActualOfferWithoutInventingQuantities() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask(ZOE_BARTER);
        String prompt = f.requests.getFirst().context();
        assertTrue(prompt.contains("this_players_barter_inquiry") && prompt.contains("resident_gives")
                && prompt.contains("player_offers"));
        f.reply("Rabbits won't get you bread from me, and I've no emeralds to pay with just now. "
                + "Could you spare one bread, though? I'm short on food, and it's a fine clear afternoon to be sitting about.");
        assertEquals(List.of("You’re offering bread for rabbit. Face me and use Swap Hands to see the trade terms."), f.sent);
        verify(f.owner, never()).openMerchant(any());
        verify(f.owner, never()).prepareApproval(any());
        verify(f.owner, never()).quote(any(), any(), any(), any());
    }

    @Test
    void reversedStructuredBarterCannotOpenEvenWhenBothItemsAreCarriedButAGenuineRefusalStands() {
        var reversed = new Fixture();
        reversed.rabbitBarter();
        reversed.carried.put("minecraft:bread", 2);
        reversed.ask("Would you trade my bread for your rabbits?");
        var wrong = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 1)),
                List.of(new ProposedAction.Item("rabbit", 1)));
        reversed.reply("I can show you the offer.", Optional.of(wrong));
        assertEquals(List.of("You’re offering bread for rabbit. Face me and use Swap Hands to see the trade terms."), reversed.sent);
        verify(reversed.owner, never()).quote(any(), any(), any(), any());
        verify(reversed.owner, never()).openMerchant(any());
        var refused = new Fixture();
        refused.rabbitBarter();
        refused.ask(ZOE_BARTER);
        String words = "Rabbits aren't something I trade in, traveller, and I'd rather keep my own.";
        refused.reply(words);
        assertEquals(List.of(words), refused.sent);
        verify(refused.owner, never()).openMerchant(any());
    }

    @Test
    void spokenBarterAloneDirectsThePlayerToTheTradeGesture() {
        var f = new Fixture();
        f.rabbitBarter();
        f.ask(ZOE_BARTER);
        f.reply("I can trade one rabbit for two bread.");
        assertEquals(List.of("You’re offering bread for rabbit. Face me and use Swap Hands to see the trade terms."), f.sent);
        verify(f.owner, never()).openMerchant(any());
        verify(f.owner, never()).prepareApproval(any());
        verify(f.owner, never()).submit(any());
    }

    @Test
    void zoesMixedBagInvitationRequiresSpareGoodsAndPreservesTheRestOfHerGreeting() {
        String greeting = "Nice to meet you too, traveller. Mornings are the best time for it, before the work gets heavy.";
        String offer = "I've got rabbits and a few seeds in my bag if you ever want them.";
        for (boolean enough : List.of(true, false)) {
            var f = new Fixture();
            f.rabbitBarter();
            when(f.owner.offer(f.actor, f.player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                    Set.of(ResidentActionPort.Kind.TRADE, ResidentActionPort.Kind.GIVE), Map.of(), List.of(), Optional.empty(), true)));
            f.carried.put("minecraft:wheat_seeds", 3);
            var rabbit = new ResidentActionPort.Terms("minecraft:rabbit", 3, 1, 3);
            var seeds = new ResidentActionPort.Terms("minecraft:wheat_seeds", 26, 1, enough ? 2 : 1);
            when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                    "minecraft:emerald", 0, List.of(rabbit, seeds), List.of())));
            f.ask("Nice to meet you.");
            f.reply(greeting + " " + offer);
            assertEquals(List.of(enough ? greeting + " " + offer : greeting), f.sent);
            verify(f.owner, never()).openMerchant(any());
            verify(f.owner, never()).submit(any());
        }
    }

    @Test
    void unlistedRabbitMayStillBeBarteredForBreadWhenTheOwnerJudgesThatExactTrade() {
        Fixture f = new Fixture();
        f.ada();
        f.carried.put("minecraft:rabbit", 2);
        when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(
                new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(),
                        List.of(new ResidentActionPort.Terms("minecraft:bread", 1, 1, 1)))));
        var turn = f.ask("I would love to trade rabbits for some bread I have if that works for you.");
        f.reply("I can trade one rabbit for one bread.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 1)), List.of(new ProposedAction.Item("bread", 1)))));
        assertTrue(turn.join().receipt().isPresent());
        var capture = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(capture.capture());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:rabbit", 1)), capture.getValue().residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), capture.getValue().playerGives());
        verify(f.owner, never()).prepareApproval(any());
    }

    @Test
    void aRefusedBillIsAnsweredWithTheOwnersCounterTerms() {
        Fixture f = new Fixture();
        f.ada();
        f.carried.put("minecraft:rabbit", 2);
        when(f.owner.quote(any(), any(), any(), any())).thenReturn(Optional.of(new ResidentActionPort.Quote(false,
                "price_too_low", List.of(new ResidentActionPort.Stack("minecraft:bread", 3)), List.of())));
        f.ask("I would love to trade rabbits for some bread I have if that works for you.");
        f.reply("I can trade one rabbit for one bread.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 1)), List.of(new ProposedAction.Item("bread", 1)))));
        // The counts are the owner's, said by the resident itself, and nothing opens.
        assertEquals(List.of("I can't do that, but 1 rabbit would cost you 3 bread."), f.sent);
        verify(f.owner, never()).openMerchant(any());
        verify(f.owner, never()).prepareApproval(any());
    }

    @Test
    void aRejectedRabbitBarterNeverPublishesAnOfferOrOpensTheWindow() {
        Fixture f = new Fixture();
        f.ada();
        f.carried.put("minecraft:rabbit", 2);
        when(f.owner.quote(any(), any(), any(), any())).thenReturn(Optional.of(
                new ResidentActionPort.Quote(false, "item_needed", List.of(), List.of())));
        var turn = f.ask("I would love to trade rabbits for some bread I have if that works for you.");
        f.reply("I can trade one rabbit for one bread.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("rabbit", 1)), List.of(new ProposedAction.Item("bread", 1)))));
        // The refusal is the resident's own plain line, with no terms; the turn is no longer dropped unsaid.
        assertEquals(List.of("I can't make that trade just now."), f.sent);
        assertEquals(List.of("Pearl could not make that trade: needing that for work or food."), f.tradeNotices);
        verify(f.owner, never()).openMerchant(any());
        verify(f.owner, never()).prepareApproval(any());
    }

    @Test
    void dialogueAloneCannotOfferAnEmeraldForBreadOrPromiseFutureCoinAtTheBell() {
        var claims = Map.of("Could I sell you a loaf?", "If you've bread to spare, I'll give one emerald a loaf, and not a penny more.",
                "that works for me", "Deal, traveller, but I've no emeralds on me just now, so I can't pay you yet. "
                        + "Bring the bread to the village bell by noon and I'll have the coin by then, I hope.");
        for (var claim : claims.entrySet()) {
            Fixture f = new Fixture();
            f.ada();
            when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                    "minecraft:emerald", 0, List.of(), List.of(new ResidentActionPort.Terms("minecraft:bread", 1, 1, 3)))));
            f.ask(claim.getKey());
            f.reply(claim.getValue());
            assertEquals(List.of("I have no emeralds to pay with right now."), f.sent);
            verify(f.owner, never()).openMerchant(any());
            verify(f.owner, never()).prepareApproval(any());
        }
    }

    @Test
    void adasActualPublishedBillUsesTheWholeOwnerLotForOneEmerald() {
        Fixture f = new Fixture(); f.ada();
        var turn = f.ask(ASK_ADA);
        f.reply(ADA_REPLY, Optional.of(logOffer(39, 39)));
        assertEquals(List.of("I can offer 39 spruce logs for 1 emerald."), f.sent);
        assertEquals(f.sent.getFirst(), turn.join().receipt().orElseThrow().residentText());
        var capture = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(capture.capture());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 1)), capture.getValue().playerGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:spruce_log", 39)), capture.getValue().residentGives());
        assertEquals(1, f.requests.size());
        verify(f.owner, never()).prepareApproval(any());
    }

    @Test
    void genuineHagglingIsSeparateAndCannotSilentlyOpenAPremiumRecipe() {
        Fixture f = new Fixture(); f.ada();
        f.ask(ASK_ADA);
        f.reply("I'd want two emeralds instead.", Optional.of(logOffer(39, 2)));
        assertEquals(List.of("My counteroffer is 39 spruce logs for 2 emeralds."), f.sent);
        verify(f.owner, never()).openMerchant(any());
        Fixture buyer = new Fixture(); buyer.ada();
        buyer.ask("Please sell me 39 spruce logs for 2 emeralds.");
        buyer.reply("Agreed.", Optional.of(logOffer(39, 2)));
        verify(buyer.owner).openMerchant(any());
        Fixture silentPremium = new Fixture(); silentPremium.ada();
        silentPremium.ask("Please show me some spruce logs.");
        silentPremium.reply("Here you go.", Optional.of(logOffer(39, 39)));
        verify(silentPremium.owner, never()).openMerchant(any());
        assertTrue(silentPremium.sent.getFirst().contains("counteroffer"));
    }

    @Test
    void refusalChangedStockAndRejectedOriginalQuoteCannotOpenAPricedSale() {
        Fixture refused = new Fixture(); refused.ada();
        refused.ask(ASK_ADA); refused.reply("I'd like to keep them.");
        verify(refused.owner, never()).openMerchant(any());
        assertEquals(List.of("I'd like to keep them."), refused.sent);
        Fixture unavailable = new Fixture(); unavailable.ada();
        var pending = unavailable.ask(ASK_ADA);
        when(unavailable.owner.quote(any(), any(), any(), any())).thenReturn(Optional.of(
                new ResidentActionPort.Quote(false, "item_needed", List.of(), List.of())));
        unavailable.reply(ADA_REPLY, Optional.of(logOffer(39, 39)));
        assertEquals(List.of("I can't make that trade just now."), unavailable.sent);
        verify(unavailable.owner, never()).openMerchant(any());
    }

    @Test
    void correctSpokenTermsKeepTheResidentsOwnWordsAndAnUnpaidPurchaseIsNeverAnnounced() {
        for (String words : List.of("The trees grew well. I'll offer 39 spruce logs for one emerald.",
                "Happy to show you the offer.", "You already paid one emerald.", "I can offer 12 spruce logs for one emerald.")) {
            Fixture f = new Fixture(); f.ada(); f.ask(ASK_ADA);
            f.reply(words, Optional.of(logOffer(39, 1)));
            assertEquals(words.contains("already paid") || words.contains("12 spruce logs") || words.equals("Happy to show you the offer.") ? "I can offer 39 spruce logs for 1 emerald." : words,
                    f.sent.getFirst());
            verify(f.owner).openMerchant(any());
        }
    }

    @Test
    void explicitRefusalAndAChangedItemCannotBeTurnedIntoTheRequestedSale() {
        Fixture refused = new Fixture(); refused.ada(); refused.ask(ASK_ADA);
        refused.reply("I won't sell those logs today.", Optional.of(logOffer(39, 39)));
        assertEquals(List.of("I can't make that trade."), refused.sent);
        verify(refused.owner, never()).openMerchant(any());
        Fixture wrong = new Fixture(); wrong.ada();
        var turn = wrong.ask(ASK_ADA);
        wrong.reply("Here is my offer.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("carrot", 39)), List.of(new ProposedAction.Item("emerald", 1)))));
        assertEquals("dialogue_merchant_terms_unconfirmed", turn.join().reason());
        assertTrue(wrong.sent.isEmpty());
        verify(wrong.owner, never()).openMerchant(any());
    }

    @Test
    void theVillageStoreUsesItsOwnLotAndNeverTheResidentsCarriedPriceOrApproval() {
        var f = new Fixture(); f.storeMerchant();
        var turn = f.ask("Please offer me 26 wheat seeds from the village store for one emerald at your current price.");
        f.reply("One emerald each. For 26 wheat seeds it costs 26 emeralds.", Optional.of(storeSeeds(26, 26)));
        assertEquals(List.of("I can get you 26 wheat seeds for 1 emerald."), f.sent);
        assertTrue(turn.join().receipt().isPresent());
        var bound = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(bound.capture());
        assertEquals(ResidentActionPort.Kind.SELL_FROM_STORE, bound.getValue().kind());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:wheat_seeds", 26)), bound.getValue().residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 1)), bound.getValue().playerGives());
        verify(f.owner, never()).quote(any(), any(), any(), any());
        verify(f.owner, never()).prepareApproval(any());
    }

    @Test
    void plainTradeRequestGetsOneCommunalRecipeWithoutGrantingPersonalStockOrAShop() {
        for (String question : List.of("Would you trade me 26 wheat seeds for an emerald?",
                "Would you sell me 26 wheat seeds for an emerald at your shop?")) {
            var f = new Fixture(); f.storeMerchant();
            when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                    "minecraft:emerald", 0, List.of(), List.of())));
            f.ask(question);
            f.reply("My shop sells 26 wheat seeds for one emerald. I have two more to spare.", Optional.of(storeSeeds(26, 1)));
            assertEquals(List.of("I can get you 26 wheat seeds for 1 emerald."), f.sent);
            verify(f.owner).openMerchant(any());
            verify(f.owner, never()).quote(any(), any(), any(), any());
            verify(f.owner, never()).prepareApproval(any());
        }
    }

    @Test
    void ownCurrencyTradesUseNeutralTermsEvenWhenTheVisitorSaysBuyAndTheModelSaysSell() {
        var f = new Fixture(); f.ada();
        f.ask("I want to buy 39 spruce logs for one emerald.");
        f.reply("I'll sell 39 spruce logs for one emerald at my shop.", Optional.of(logOffer(39, 1)));
        assertEquals(List.of("I can offer 39 spruce logs for 1 emerald."), f.sent);
        verify(f.owner).openMerchant(any());

        var other = new Fixture(); other.ada();
        other.ask("Show me 39 spruce logs for one emerald.");
        other.reply("I can offer 39 spruce logs for one emerald. The guild shop is a separate matter.", Optional.of(logOffer(39, 1)));
        assertEquals(List.of("I can offer 39 spruce logs for one emerald. The guild shop is a separate matter."), other.sent);
        verify(other.owner).openMerchant(any());
    }

    @Test
    void noActionDiscussionDoesNotEstablishAVillageShopOrOpenATrade() {
        var f = new Fixture(); f.ada();
        f.ask("What can I trade for?");
        f.reply("At my village store, I can sell you spruce logs. We can talk terms.", Optional.empty());
        assertEquals(List.of("I can trade you spruce logs. We can talk terms."), f.sent);
        verify(f.owner, never()).openMerchant(any());

        var other = new Fixture(); other.ada();
        other.ask("Does a guild shop take diamonds?");
        other.reply("Ask at the guild shop. You can store tools in a chest.", Optional.empty());
        assertEquals(List.of("Ask at the guild shop. You can store tools in a chest."), other.sent);
        verify(other.owner, never()).openMerchant(any());

        var premises = new Fixture(); premises.ada();
        premises.ask("Are you the one who runs a shop here?");
        premises.reply("I run the bakery. My trade is working the ovens.", Optional.empty());
        assertEquals(List.of("My trade is working the ovens."), premises.sent);
        verify(premises.owner, never()).openMerchant(any());
    }

    @Test
    void anUnattributedSourceForGoodsCreatesNeitherAShopNorPermissionToUseVillageStock() {
        for (String question : List.of("Where would the spruce logs come from?", "What would you trade for a spruce log?")) {
            Fixture f = new Fixture(); f.ada();
            f.ask(question);
            f.reply("I'd get them from the store.", Optional.empty());
            assertEquals(List.of("I can't confirm where those would come from."), f.sent);
            verify(f.owner, never()).openMerchant(any());
        }
    }

    @Test
    void askingAboutAJobDoesNotPrimePricesButAnActualTradeQuestionStillHasThem() {
        var f = new Fixture(); f.ada();
        f.ask("Are you the one who runs a shop here?");
        assertFalse(f.requests.getFirst().context().contains("goods_prices"));
        f.reply("I'm a baker.", Optional.empty());
        f.ask("Do you run a shop, and what would you trade me for a spruce log?");
        assertTrue(f.requests.getLast().context().contains("goods_prices"));
    }

    @Test
    void diamondsCanBeTenderForAnExactCommunalTrade() {
        var f = new Fixture(); f.storeMerchant();
        f.prices.put(f.player, Optional.of(new ResidentActionPort.Prices("minecraft:diamond", 0,
                List.of(new ResidentActionPort.Terms("minecraft:wheat_seeds", 26, 1, 52)), List.of())));
        f.ask("Would you trade me 26 wheat seeds for a diamond?");
        f.reply("I'll sell you 26 wheat seeds for a diamond.", Optional.of(new ProposedAction("sell_from_store", "", "",
                List.of(new ProposedAction.Item("wheat seeds", 26)), List.of(new ProposedAction.Item("diamond", 1)))));
        assertEquals(List.of("I can get you 26 wheat seeds for 1 diamond."), f.sent);
        var bill = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(bill.capture());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:diamond", 1)), bill.getValue().playerGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:wheat_seeds", 26)), bill.getValue().residentGives());
    }

    @Test
    void anExactBillOnlyTheVillageStockListsIsNotAnsweredWithASmallerCarriedAmount() {
        // the test server, 2026-11-22: asked for the listed 15 dirt for an emerald, Isaac countered with the 5 he carried.
        var carriedDirt = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("dirt", 5)),
                List.of(new ProposedAction.Item("emerald", 1)));
        var f = dirtInBothStocks();
        f.ask("Could I have 15 dirt for an emerald?");
        f.reply("I can spare five dirt for an emerald.", Optional.of(carriedDirt));
        assertEquals(List.of("I can get you 15 dirt for 1 emerald."), f.sent);
        var bill = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
        verify(f.owner).openMerchant(bill.capture());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 1)), bill.getValue().playerGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:dirt", 15)), bill.getValue().residentGives());
        verify(f.owner, never()).quote(any(), any(), any(), any());

        // Village stock proposed in an amount that is no whole lot is mended the same way, where it was dropped unsaid.
        // So is the action alone with no goods or price (Matthew, the test server, 2026-11-22: gives=none asks=none).
        for (var wrong : List.of(new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("dirt", 10)),
                List.of(new ProposedAction.Item("emerald", 1))), new ProposedAction("sell_from_store", "", "", List.of(), List.of()),
                new ProposedAction("trade", "", "", List.of(), List.of()))) {
            var mended = dirtInBothStocks();
            mended.ask("Could I have 15 dirt for an emerald?");
            mended.reply("Here is what I can do.", Optional.of(wrong));
            assertEquals(List.of("I can get you 15 dirt for 1 emerald."), mended.sent);
            verify(mended.owner).openMerchant(any());
        }
        var declined = dirtInBothStocks();
        declined.ask("Could I have 15 dirt for an emerald?");
        declined.reply("I won't trade dirt today.", Optional.of(carriedDirt));
        verify(declined.owner, never()).openMerchant(any());

        // A bill neither stock lists and a named carried source leave the proposal as the resident made it.
        for (String input : List.of("Could I have 20 dirt for an emerald?", "Could I have 15 dirt for two emeralds?",
                "Could I have 15 dirt from what you carry for an emerald?")) {
            var kept = dirtInBothStocks();
            kept.ask(input);
            kept.reply("I can spare five dirt for an emerald.", Optional.of(carriedDirt));
            verify(kept.owner, never()).storeQuote(any(), any(), any(), any());
        }
    }

    private static Fixture dirtInBothStocks() {
        var f = new Fixture(); f.storeMerchant();
        f.carried.put("minecraft:dirt", 5);
        when(f.owner.prices(f.actor, f.player)).thenReturn(Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:dirt", 5, 1, 5)), List.of())));
        f.prices.put(f.player, Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:dirt", 15, 1, 43)), List.of())));
        return f;
    }

    @Test
    void aProposalThatIsExactlyTheBillAskedForOpensEvenWhenTheReplyHedges() {
        // the test server, 2026-11-22: "Could I have 1 chest for 1 emerald?" drew "My counteroffer is 1 chest for 1 emerald."
        Fixture f = new Fixture(); f.ada();
        f.ask("Could I have 39 spruce logs for 1 emerald?");
        f.reply("I can't spare more than that, but 39 spruce logs for an emerald I can do instead of nothing.", Optional.of(logOffer(39, 1)));
        assertEquals(List.of("I can offer 39 spruce logs for 1 emerald."), f.sent);
        verify(f.owner).openMerchant(any());
        // The live case itself: one chest listed at one emerald with one to spare, after a first turn that listed the goods.
        Fixture leo = new Fixture(); leo.ada();
        leo.carried.put("minecraft:chest", 1);
        when(leo.owner.prices(leo.actor, leo.player)).thenReturn(Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:spruce_log", 31, 1, 22), new ResidentActionPort.Terms("minecraft:chest", 1, 1, 1)), List.of())));
        leo.ask("What would you trade me from what you carry yourself for one emerald?");
        leo.reply("For one emerald: 31 spruce logs or a chest. Say which one you want.", Optional.empty());
        leo.ask("Could I have 1 chest for 1 emerald?");
        leo.reply("A chest for an emerald, then.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("chest", 1)), List.of(new ProposedAction.Item("emerald", 1)))));
        assertEquals("I can offer 1 chest for 1 emerald.", leo.sent.getLast());
        verify(leo.owner).openMerchant(any());
        // A visitor who names a dearer bill than the listing ("Could I have 1 chest for 1 emerald?" where fifteen go for
        // one) has asked for it: the owner judges it and the window opens, where it was said back as a counteroffer.
        Fixture dear = new Fixture(); dear.ada();
        dear.carried.put("minecraft:chest", 1);
        when(dear.owner.prices(dear.actor, dear.player)).thenReturn(Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:chest", 15, 1, 1)), List.of())));
        dear.ask("Could I have 1 chest for 1 emerald?");
        dear.reply("One chest for one emerald, then.", Optional.of(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("chest", 1)), List.of(new ProposedAction.Item("emerald", 1)))));
        assertFalse(dear.sent.getLast().contains("counteroffer"), dear.sent.toString());
        verify(dear.owner).openMerchant(any());
        // A dearer bill than the one asked for is still a counteroffer.
        Fixture dearer = new Fixture(); dearer.ada();
        dearer.ask("Could I have 39 spruce logs for 1 emerald?");
        dearer.reply("I'd want two emeralds instead.", Optional.of(logOffer(39, 2)));
        assertEquals(List.of("My counteroffer is 39 spruce logs for 2 emeralds."), dearer.sent);
        verify(dearer.owner, never()).openMerchant(any());
    }

    @Test
    void aNegatedOrDuplicatedTradeRequestCannotOpenAnUnwantedBill() {
        for (String input : List.of("Don't trade me 26 wheat seeds for an emerald.",
                "Would you trade me 26 wheat seeds for one emerald or two emeralds?")) {
            var f = new Fixture(); f.storeMerchant();
            f.ask(input);
            f.reply("I can offer 26 wheat seeds for one emerald.", Optional.of(storeSeeds(26, 1)));
            verify(f.owner, never()).openMerchant(any());
            verify(f.owner, never()).storeQuote(any(), any(), any(), any());
        }
    }

    @Test
    void spokenDirectionAlwaysFollowsTheJudgedBillWhateverTheInputOrNativeSource() {
        for (String lead : List.of("Would you trade me ", "Could I have ", "Please offer me ")) {
            for (String kind : List.of("trade", "sell_from_store")) {
                boolean communal = kind.equals("sell_from_store");
                Fixture f = new Fixture();
                if (communal) { f.storeMerchant(); } else { f.ada(); }
                String goods = communal ? "26 wheat seeds" : "39 spruce logs";
                f.ask(lead + goods + " for one emerald?");
                f.reply("I'll give you one emerald for " + goods + ".", Optional.of(communal ? storeSeeds(26, 1) : logOffer(39, 1)));
                assertEquals(List.of((communal ? "I can get you " : "I can offer ") + goods + " for 1 emerald."), f.sent);
                var recipe = org.mockito.ArgumentCaptor.forClass(ResidentActionPort.Ask.class);
                verify(f.owner).openMerchant(recipe.capture());
                assertEquals("minecraft:emerald", recipe.getValue().playerGives().getFirst().itemKey());
                assertEquals(communal ? 26 : 39, recipe.getValue().residentGives().getFirst().count());
                verify(f.owner, never()).prepareApproval(any());
            }
        }
    }

    @Test
    void aResidentCanProposeOneOwnersExactTermsEvenWhenBothSourcesHaveTheItem() {
        var f = new Fixture(); f.storeMerchant();
        f.ask("Would you trade me 26 wheat seeds for an emerald?");
        f.reply("I can offer 26 wheat seeds for one emerald.", Optional.of(storeSeeds(26, 1)));
        assertEquals(List.of("I can offer 26 wheat seeds for one emerald."), f.sent);
        verify(f.owner).openMerchant(any());
        verify(f.owner, org.mockito.Mockito.atLeastOnce()).storeQuote(any(), any(), any(), any());
        verify(f.owner, never()).quote(any(), any(), any(), any());
    }

    @Test
    void aStoreProposalCannotSurviveMissingOwnerPermissionChangedSupplyOrANamedCarriedSource() {
        var lost = new Fixture(); lost.storeMerchant();
        var turn = lost.ask("Show me the village store offer.");
        when(lost.owner.offer(lost.actor, lost.player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                Set.of(ResidentActionPort.Kind.TRADE), Map.of(), List.of(), Optional.empty(), true)));
        lost.reply("I'll show you.", Optional.of(storeSeeds(26, 1)));
        assertTrue(lost.sent.isEmpty()); verify(lost.owner, never()).openMerchant(any());
        assertTrue(Set.of("dialogue_merchant_unavailable", "dialogue_prices_changed").contains(turn.join().reason()));
        var wrong = new Fixture(); wrong.storeMerchant();
        wrong.ask("Show me 26 wheat seeds from what you carry.");
        wrong.reply("I'll show you.", Optional.of(storeSeeds(26, 1)));
        assertTrue(wrong.sent.isEmpty()); verify(wrong.owner, never()).openMerchant(any());
        var shortStock = new Fixture(); shortStock.storeMerchant();
        shortStock.ask("Please offer me 26 wheat seeds from the village store for one emerald at your current price.");
        when(shortStock.owner.storeQuote(any(), any(), any(), any())).thenReturn(Optional.empty());
        shortStock.reply("Agreed.", Optional.of(storeSeeds(26, 1)));
        assertEquals(List.of("I can't make that trade just now."), shortStock.sent); verify(shortStock.owner, never()).openMerchant(any());
    }

    @Test
    void theVillageStoreKeepsExplicitPremiumAndBothOriginalBarterLinesApartFromTheListedPrice() {
        var bid = new Fixture(); bid.storeMerchant();
        bid.ask("Please sell me 26 wheat seeds from the village store for 3 emeralds.");
        bid.reply("Very well.", Optional.of(storeSeeds(26, 3)));
        assertEquals(List.of("I can show you 26 wheat seeds for the 3 emeralds you offered."), bid.sent);
        verify(bid.owner).openMerchant(any());
        var recipe = new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("wheat seeds", 26)),
                List.of(new ProposedAction.Item("emerald",1), new ProposedAction.Item("apple",2)));
        for (String tender : List.of("two apples and one emerald", "one emerald", "one emerald and four apples")) {
            var f = new Fixture(); f.storeMerchant();
            f.ask("Please sell me 26 wheat seeds from the village store for " + tender + ".");
            f.reply("Let's see.", Optional.of(recipe));
            if (tender.startsWith("two apples")) {
                assertEquals(List.of("I can offer 26 wheat seeds for 1 emerald and 2 apples."), f.sent);
                verify(f.owner).openMerchant(any());
            } else {
                assertEquals(List.of("My counteroffer is 26 wheat seeds for 1 emerald and 2 apples."), f.sent);
                verify(f.owner, never()).openMerchant(any());
            }
            verify(f.owner, never()).quote(any(), any(), any(), any());
        }
    }

    private static ProposedAction storeSeeds(int seeds, int payment) {
        return new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("wheat seeds", seeds)),
                List.of(new ProposedAction.Item("emerald", payment)));
    }

    private static ProposedAction logOffer(int logs, int emeralds) {
        return new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("spruce log", logs)),
                List.of(new ProposedAction.Item("emerald", emeralds)));
    }

    static ResidentActionPort.Prices prices(int items, int money) {
        return new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:wheat_seeds", items, money, 78)), List.of());
    }

    static final class Fixture implements PlayerDialoguePort {
        final UUID player = UUID.randomUUID();
        final UUID actor = UUID.randomUUID();
        final UUID character;
        final UUID entity = UUID.randomUUID();
        final DialogueTarget target;
        DialogueTarget currentTarget;
        boolean available = true;
        boolean permitted = true;
        boolean ownerPresent = true;
        List<UUID> listeners = List.of();
        List<UUID> publishedListeners = List.of();
        final ActorMindService minds = mock(ActorMindService.class);
        final ResidentActionPort owner = mock(ResidentActionPort.class);
        final Map<UUID, Optional<ResidentActionPort.Prices>> prices = new HashMap<>();
        final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
        final Map<String,Integer> carried = new HashMap<>();
        final List<String> sent = new ArrayList<>();
        final List<String> tradeNotices = new ArrayList<>();
        final List<LanguageModelRequest> requests = new ArrayList<>();
        CompletableFuture<LanguageModelResult> generated;
        final PlayerDialogueService service;

        Fixture() {
            this(List.of());
        }

        Fixture(List<PaidTalk.Offer> forPay) {
            this(forPay, UUID.randomUUID(), "farmer");
        }

        Fixture(List<PaidTalk.Offer> forPay, UUID character, String occupation) {
            this.character = character;
            target = new DialogueTarget(actor, character, entity, player, "Interface", "Pearl");
            currentTarget = target;
            ActorMemoryBindings bindings = new ActorMemoryBindings(4);
            var binding = bindings.bind(actor, character);
            var resident = new VillagerMindContext(actor, character, "Pearl", occupation, "female", "home", "STANDARD",
                    Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
            when(minds.bind(actor)).thenReturn(ApiResult.success(binding));
            when(minds.captureResident(binding)).thenReturn(ApiResult.success(resident));
            when(minds.isCurrent(binding)).thenReturn(true);
            when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
            when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
                requests.add(PlayerDialogueGrounding.ground(call.getArgument(1), resident));
                generated = new CompletableFuture<>();
                return generated;
            });
            prices.put(player, Optional.of(prices(26, 1)));
            when(owner.offer(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                    Set.of(ResidentActionPort.Kind.SELL_FROM_STORE), Map.of(), List.of(), Optional.empty())));
            when(owner.storePrices(any(), any())).thenAnswer(call -> prices.getOrDefault(call.getArgument(1), Optional.empty()));
            var holds = new ConversationHolds(Optional::empty, () -> true, callbacks::add, line -> { });
            var actions = new ConversationActions(() -> ownerPresent ? Optional.of(owner) : Optional.empty(),
                    id -> new ActionSenses(carried, List.of()), (id, text) -> { assertEquals(player, id); tradeNotices.add(text); });
            TurnKnowledge knowledge = spy(TurnKnowledge.plain());
            if (!forPay.isEmpty()) {
                // A fixed already-authorized Minds offer at the publication seam; formation/privacy
                // and payment are independently exercised by PaidTalk/TurnMemories/Actions controls.
                doAnswer(call -> {
                    Object prompt = call.callRealMethod();
                    DialogueSession session = call.getArgument(0);
                    session.forPay = List.copyOf(forPay);
                    return prompt;
                }).when(knowledge).prompt(any(), any(), any(), any(), any(), any());
            }
            service = new PlayerDialogueService(minds, this, callbacks::add, () -> true,
                    Clock.fixed(Instant.parse("2026-11-17T17:00:00Z"), ZoneOffset.UTC),
                    new PlayerDialogueSettings(true, 4, 4, 6), mock(ConversationMemoryWriter.class), holds, actions,
                    knowledge, line -> { });
        }

        CompletableFuture<DialogueTurnResult> ask() {
            return ask("What does the village store charge for wheat seeds?");
        }

        void storeMerchant() {
            when(owner.offer(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                    Set.of(ResidentActionPort.Kind.TRADE, ResidentActionPort.Kind.SELL_FROM_STORE), Map.of(), List.of(), Optional.empty(), true, true)));
            when(owner.prices(actor, player)).thenReturn(Optional.of(DialoguePriceFreshnessTest.prices(1, 1)));
            when(owner.storeQuote(any(), any(), any(), any())).thenReturn(Optional.of(
                    new ResidentActionPort.Quote(true, "", List.of(), List.of())));
            when(owner.openMerchant(any())).thenReturn(CompletableFuture.completedFuture(Optional.of(UUID.randomUUID())));
        }

        void rabbitBarter() {
            ada();
            carried.clear();
            carried.put("minecraft:rabbit", 3);
            when(owner.prices(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                    "minecraft:emerald", 0, List.of(),
                    List.of(new ResidentActionPort.Terms("minecraft:bread", 1, 1, 1)))));
        }

        void ada() {
            carried.put("minecraft:spruce_log", 92);
            when(owner.offer(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                    Set.of(ResidentActionPort.Kind.TRADE), Map.of(), List.of(), Optional.empty(), true)));
            when(owner.prices(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                    List.of(new ResidentActionPort.Terms("minecraft:spruce_log",39,1,92)), List.of())));
            when(owner.quote(any(),any(),any(),any())).thenReturn(Optional.of(new ResidentActionPort.Quote(true,"",List.of(),List.of())));
            when(owner.openMerchant(any())).thenReturn(CompletableFuture.completedFuture(Optional.of(UUID.randomUUID())));
        }

        CompletableFuture<DialogueTurnResult> ask(String input) {
            int previous = requests.size();
            var turn = service.say(player, entity, input);
            drain();
            assertEquals(previous + 1, requests.size());
            return turn;
        }

        void reply(String text) {
            reply(text, Optional.empty());
        }

        void reply(String text, Optional<ProposedAction> proposal) {
            generated.complete(LanguageModelResult.completed(requests.getLast(), text, proposal));
            drain();
        }

        void drain() {
            while (!callbacks.isEmpty()) {
                callbacks.removeFirst().run();
            }
        }

        @Override
        public boolean isItem(String key) {
            return Set.of("minecraft:rabbit", "minecraft:bread", "minecraft:spruce_log", "minecraft:wheat_seeds",
                    "minecraft:emerald", "minecraft:diamond").contains(key);
        }

        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
            return available ? ApiResult.success(currentTarget)
                    : ApiResult.failure(ApiOutcome.UNAVAILABLE, "world_unavailable", "Unavailable.");
        }

        @Override
        public boolean publish(DialogueTarget expected, String text) {
            if (!permitted || !available || !currentTarget.equals(expected)) {
                return false;
            }
            sent.add(text);
            return true;
        }

        @Override
        public boolean publish(DialogueTarget expected, String text, List<UUID> capturedListeners, java.util.Set<UUID> participants) {
            publishedListeners = List.copyOf(capturedListeners);
            return publish(expected, text);
        }

        @Override
        public List<UUID> listeners(DialogueTarget expected) {
            return listeners;
        }

        @Override
        public boolean permitted(UUID playerId) {
            return permitted;
        }

        @Override
        public Presence presence(DialogueTarget expected) {
            return Presence.PRESENT;
        }

        @Override
        public void notice(UUID playerId, String text) { }
    }
}
