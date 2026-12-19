package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for {@link ConversationActions}: what is submitted, what waits for the player's
 * consent, that a trade the behavior owner would refuse is never put to the player, what the
 * player is told, what ends with the conversation, and that an errand which outlives it is
 * watched until its end is logged; and, for what a resident tells only for pay, that the player
 * is asked for exactly the offered price whatever the reply asked, that only a hand-over reported
 * done counts as payment, and that nobody is asked to pay for somebody who was not on offer.
 *
 * <p>The behavior owner is a fake port that accepts or refuses on the test's say-so and lets the
 * test end a request with a code. Nothing here proves how Villagers judges or carries out a
 * request; it proves only what this owner asks for and how it reads the answers.
 */
final class ConversationActionsTest {
    private final UUID player = UUID.randomUUID();
    private final DialogueTarget target =
            new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), player, "Sam", "Bob");
    private final RequestOwnerFixture port = new RequestOwnerFixture();
    private final List<String> notices = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private boolean portPresent = true;
    private final ApprovalTestHarness approvals = new ApprovalTestHarness(
            () -> portPresent ? Optional.of(port) : Optional.empty(), target -> () -> true, Runnable::run,
            (id, text) -> notices.add(text));
    private final List<PaidTalk.Offer> sold = approvals.sold;
    private final List<UUID> soldBy = approvals.soldBy;
    private final ConversationActions actions = new ConversationActions(
            () -> portPresent ? Optional.of(port) : Optional.empty(),
            actor -> new ActionSenses(Map.of("minecraft:bread", 6), List.of()),
            (id, text) -> notices.add(text), logged::add, approvals.approvals);

    @Test
    void aTradeOrPaidErrandWhoseOwnerGivesNoJudgementIsNeverPutToThePlayer() {
        port.store = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 4, 1, 20)), List.of()));
        port.craft = Optional.of(new ResidentActionPort.CraftOffer("minecraft:emerald", List.of(
                new ResidentActionPort.CraftTerms("minecraft:bucket", 1, 2, 3,
                        List.of(new ResidentActionPort.Stack("minecraft:iron_ingot", 3)), 2400)), Optional.empty()));
        port.hire = Optional.of(new ResidentActionPort.HireOffer("minecraft:emerald",
                List.of(new ResidentActionPort.HireTerms("porter", 10, 1)), Map.of(), 20));
        List<ProposedAction> errands = List.of(
                new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("bread", 4)),
                        List.of(new ProposedAction.Item("emerald", 1))),
                new ProposedAction("craft_to_order", "", "", List.of(new ProposedAction.Item("bucket", 1)),
                        List.of(new ProposedAction.Item("emerald", 2))),
                new ProposedAction("hire", "porter", "10", List.of(), List.of(new ProposedAction.Item("emerald", 1))),
                new ProposedAction("plant", "", "", List.of(new ProposedAction.Item("oak sapling", 1)),
                        List.of(new ProposedAction.Item("oak sapling", 1))),
                new ProposedAction("place_blocks", "", "", List.of(), List.of(new ProposedAction.Item("cobblestone", 3))),
                new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                        List.of(new ProposedAction.Item("emerald", 1))));
        port.quote = Optional.empty();
        for (ProposedAction errand : errands) {
            notices.clear();
            actions.perform(target, errand);
            assertEquals(List.of("Bob could not do that: it cannot be worked out just now."), notices, errand.action());
            assertFalse(approvals.click(target, true), errand.action() + ": no offer is waiting for a right-click");
            assertTrue(logged.getLast().contains("kind=" + errand.action() + " outcome=refused code=quote_unavailable"),
                    logged.getLast());
        }
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aStarvingResidentsHungerForFoodIsToldWithItsOfferAndItsRefusalInWords() {
        port.quote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of(), true));
        actions.perform(target, new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 1)),
                List.of(new ProposedAction.Item("cooked beef", 2))));
        assertTrue(approvals.shown.isEmpty(), "Even a fair food trade needs the merchant");
        approvals.click(target, false);

        port.quote = Optional.of(new ResidentActionPort.Quote(false, "starving_keeps_food", List.of(), List.of()));
        actions.perform(target, new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals("Bob could not make that trade: it is starving and will not part with food.", notices.getLast());
    }

    @Test
    void aFinishedFightIsToldToThePlayerWithHowItEnded() {
        ConversationActions fighting = new ConversationActions(() -> Optional.of(port),
                actor -> new ActionSenses(Map.of(), List.of(new ActionSenses.Hostile(UUID.randomUUID(),
                        "minecraft:husk", 6))),
                (id, text) -> notices.add(text), logged::add, null);
        fighting.perform(target, new ProposedAction("fight", "", "husk", List.of(), List.of()));
        assertEquals(Kind.FIGHT, port.submitted.getLast().kind());
        assertTrue(fighting.keepsCompany(target), "a fight keeps the talk open while the resident chases the mob");
        port.end(true, "target_defeated");
        fighting.sweep(target, 20);
        assertEquals("Bob finished fighting a hostile mob (the mob was beaten).", notices.getLast());
    }

    @Test
    void withNoPortNothingIsOfferedAndAProposalIsRefusedAloud() {
        portPresent = false;
        assertTrue(actions.menu(target).isEmpty());
        assertTrue(ConversationActions.none().menu(target).isEmpty());

        actions.perform(target, proposal("follow"));

        assertEquals(List.of("Bob could not do that: not possible right now."), notices);
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void anOfferedActionIsSubmittedAndShowsAsWhatTheResidentIsDoing() {
        actions.perform(target, proposal("follow"));

        assertEquals(1, port.submitted.size());
        ResidentActionPort.Ask ask = port.submitted.getFirst();
        assertEquals(Kind.FOLLOW, ask.kind());
        assertEquals(target.actorId(), ask.actorId());
        assertEquals(target.characterId(), ask.characterId());
        assertEquals(player, ask.playerId());
        assertTrue(notices.isEmpty(), "the resident's own line announced it");
        assertTrue(actions.keepsCompany(target));
        assertEquals("following them", actions.menu(target).orElseThrow().context()
                .getAsJsonObject("owner_request_in_progress").get("intent").getAsString());
    }

    @Test
    void aResidentLeadingThePlayerKeepsTheConversationOpenWhileTheyAreApart() {
        actions.perform(target, new ProposedAction("lead", "home", "", List.of(), List.of()));

        assertEquals(Kind.LEAD, port.submitted.getFirst().kind());
        assertTrue(actions.keepsCompany(target), "a leader walks ahead of the player it shows the way");
    }

    @Test
    void aRefusedRequestTellsThePlayerWhyAndIsRememberedForTheNextTurn() {
        port.refusal = "item_needed";

        actions.perform(target, new ProposedAction("give", "", "", List.of(new ProposedAction.Item("bread", 5)), List.of()));

        assertEquals(List.of("Bob could not do that: needing that for work or food."), notices);
        assertFalse(actions.keepsCompany(target));
        assertEquals("you could not start handing them items: needing that for work or food",
                actions.menu(target).orElseThrow().context().get("last_thing_you_did_for_them").getAsString());

        actions.perform(target, proposal("go_to"));
        assertEquals("Bob could not do that: it knows no such place.", notices.getLast());
    }

    @Test
    void aJudgedNativeTradeOffersTheExactRecipeToItsOriginalPlayerWithoutChargingOrUsingApprovals() {
        port.carriesMerchant = true;
        port.prices = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 4,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 2, 1, 8)), List.of()));
        ProposedAction buy = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                List.of(new ProposedAction.Item("emerald", 1)));
        var offered = actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do");
        assertTrue(offered.get("trade").getAsString().contains("taking the native result"));
        assertFalse(offered.has("sell_from_store"));
        actions.perform(target, buy);
        var original = port.merchantOpens.getFirst();
        assertEquals(target.actorId(), original.actorId());
        assertEquals(target.characterId(), original.characterId());
        assertEquals(target.playerId(), original.playerId());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), original.residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 1)), original.playerGives());
        assertFalse(logged.stream().anyMatch(line -> line.contains("outcome=opened")));
        port.merchantWindow.complete(Optional.of(UUID.randomUUID()));
        assertEquals(1, logged.stream().filter(line -> line.contains("outcome=opened code=native_merchant")).count());
        assertEquals(1, port.merchantOpens.size());
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.shown.isEmpty());
        assertTrue(sold.isEmpty());
    }

    @Test
    void aChangedOrUnconfirmedOwnerQuoteCannotPurchaseThroughChatOrRetryTheWindow() {
        port.carriesMerchant = true;
        port.prices = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 4,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 2, 1, 8)), List.of()));
        ProposedAction buy = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                List.of(new ProposedAction.Item("emerald", 1)));
        actions.perform(target, new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 7)),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertTrue(port.merchantOpens.isEmpty(), "six carried bread cannot silently replace the seven proposed");
        port.quote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low", List.of(), List.of()));
        actions.perform(target, buy);
        port.quote = Optional.empty();
        actions.perform(target, buy);
        assertTrue(port.merchantOpens.isEmpty());
        port.quote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, buy);
        port.merchantWindow.completeExceptionally(new IllegalStateException("owner lost"));
        assertEquals(1, port.merchantOpens.size());
        assertTrue(logged.stream().anyMatch(line -> line.contains("outcome=unconfirmed code=native_merchant")));
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.shown.isEmpty());
        assertTrue(sold.isEmpty());
    }

    @Test
    void goodsRequireTheRealMerchantAndHaveNoChatConsentSurrogate() {
        actions.perform(target, new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertTrue(port.submitted.isEmpty()); assertTrue(approvals.shown.isEmpty());
        assertEquals(List.of("Goods trades need the merchant window, which is not available yet."), notices);
    }

    @Test
    void aCompletedBarterSaysOnlyTheCountVillagersJudgedAndOpensNothing() {
        // Sam chose "Let Villagers set the count" (2026-12-06): the bill asks for all the resident carries,
        // and Villagers' counter is the most of it the player's offer pays for.
        ActionMenu menu = actions.menu(target).orElseThrow();
        ProposedAction completed = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 4)),
                List.of(new ProposedAction.Item("emerald", 1)));
        port.quote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low", List.of(),
                List.of(new ResidentActionPort.Stack("minecraft:bread", 2))));

        assertEquals(Optional.of("For your 1 emerald I could give you 2 bread."), actions.completedBill(target, menu, completed));
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 4)), port.quotedResidentGives);
        assertTrue(port.submitted.isEmpty()); assertTrue(approvals.shown.isEmpty()); assertTrue(notices.isEmpty());
        assertTrue(actions.menu(target).orElseThrow().context().get("last_thing_you_did_for_them").getAsString()
                .contains("propose exactly that trade"));

        port.quote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        assertEquals(Optional.of("For your 1 emerald I could give you 4 bread."), actions.completedBill(target, menu, completed));

        port.quote = Optional.of(new ResidentActionPort.Quote(false, "item_needed", List.of(), List.of()));
        assertEquals(Optional.of(MerchantSale.REFUSED_BILL), actions.completedBill(target, menu, completed));
    }

    @Test
    void aTradeUnderTheResidentsPriceIsNotPutToThePlayerAndBothAreToldWhatItWouldTake() {
        ProposedAction trade = new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 4)),
                List.of(new ProposedAction.Item("emerald", 1)));
        port.quote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low",
                List.of(new ResidentActionPort.Stack("minecraft:emerald", 2)),
                List.of(new ResidentActionPort.Stack("minecraft:bread", 2))));

        actions.perform(target, trade);

        assertEquals(List.of("Bob could not make that trade: that is under its price. By its prices 4 bread would "
                + "cost 2 emeralds."), notices);
        assertFalse(approvals.click(target, true), "nothing waits for the player's consent");
        assertTrue(port.submitted.isEmpty());
        assertEquals("the trade you proposed was not made, that is under its price: by your prices 4 bread would cost "
                + "2 emeralds", actions.menu(target).orElseThrow().context().get("last_thing_you_did_for_them").getAsString());
        assertEquals("Resident request: kind=trade outcome=refused code=price_too_low player=" + player + " actor="
                + target.actorId(), logged.getLast());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 4)), port.quotedResidentGives);

        notices.clear();
        port.quote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low", List.of(),
                List.of(new ResidentActionPort.Stack("minecraft:bread", 2))));
        actions.perform(target, trade);
        assertEquals(List.of("Bob could not make that trade: that is under its price. By its prices 1 emerald could be "
                + "traded for 2 bread."), notices, "with no price for the whole, what the offer does pay for");

        notices.clear();
        port.quote = Optional.of(new ResidentActionPort.Quote(false, "item_needed", List.of(), List.of()));
        actions.perform(target, trade);
        assertEquals(List.of("Bob could not make that trade: needing that for work or food."), notices);

        notices.clear();
        port.quote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, trade);
        assertTrue(approvals.shown.isEmpty(), "A fair goods quote still needs the actual merchant");
        assertFalse(approvals.click(target, true));

        port.quote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low", List.of(), List.of()));
        actions.perform(target, new ProposedAction("give", "", "", List.of(new ProposedAction.Item("bread", 1)), List.of()));
        assertEquals(Kind.GIVE, port.submitted.getLast().kind(), "only a trade has a price to be judged by");
    }

    @Test
    void approvedStoreOfferTracksItsOwnNativeSessionOnlyAfterPhysicalOpen() {
        port.storesMerchant = true;
        port.store = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(
                new ResidentActionPort.Terms("minecraft:bread", 4, 1, 12)), List.of()));
        port.storeQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        var can = actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do");
        assertTrue(can.has("sell_from_store")); assertFalse(can.has("trade"));
        actions.perform(target, new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("bread", 8)),
                List.of(new ProposedAction.Item("emerald", 2))));
        assertEquals(Kind.SELL_FROM_STORE, port.merchantOpens.getFirst().kind());
        assertFalse(logged.stream().anyMatch(line -> line.contains("outcome=opened")));
        port.merchantWindow.complete(Optional.of(UUID.randomUUID()));
        assertTrue(logged.stream().anyMatch(line -> line.contains("kind=sell_from_store outcome=opened code=native_merchant")));
        assertTrue(approvals.shown.isEmpty()); assertTrue(port.submitted.isEmpty()); assertTrue(sold.isEmpty());
    }

    @Test
    void aStoreSaleCannotQuoteOrChargeTheWholePriceForOnlyPartialStock() {
        port.store = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 4, 1, 7),
                        new ResidentActionPort.Terms("minecraft:apple", 1, 1, 3)), List.of()));
        var bill = List.of(new ProposedAction.Item("emerald", 2));
        var eight = new ProposedAction.Item("bread", 8);
        port.storeQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, new ProposedAction("sell_from_store", "", "", List.of(eight), bill));
        assertTrue(port.quotedStoreGives.isEmpty(), "seven of eight must never reach the eight-for-two quote");
        actions.perform(target, new ProposedAction("sell_from_store", "", "",
                List.of(new ProposedAction.Item("apple", 1), eight), bill));
        assertTrue(port.quotedStoreGives.isEmpty(), "one short item refuses the entire bill");
        assertTrue(port.merchantOpens.isEmpty());
        assertTrue(approvals.shown.isEmpty());
        actions.perform(target, new ProposedAction("sell_from_store", "", "",
                List.of(new ProposedAction.Item("bread", 4)), List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 4)), port.quotedStoreGives);
        assertTrue(port.merchantOpens.isEmpty(), "resident ownership still has to enable actual native Store sales");
    }

    @Test
    void aSaleFromTheStoreIsJudgedByTheStoresPricesAndPutToThePlayerForTheirRightClick() {
        port.store = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 4, 1, 20)), List.of()));
        assertEquals(20, actions.menu(target).orElseThrow().context().getAsJsonObject("goods_prices")
                .getAsJsonObject("sell_from_store").getAsJsonArray("available_from_shared_supplies").get(0).getAsJsonObject()
                .get("village_can_spare").getAsInt());
        ProposedAction sale = new ProposedAction("sell_from_store", "", "", List.of(new ProposedAction.Item("bread", 8)),
                List.of(new ProposedAction.Item("emerald", 1)));

        port.storeQuote = Optional.of(new ResidentActionPort.Quote(false, "price_too_low",
                List.of(new ResidentActionPort.Stack("minecraft:emerald", 2)), List.of()));
        actions.perform(target, sale);
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 8)), port.quotedStoreGives);
        assertEquals(List.of("Bob could not make that trade: that is under its price. By its prices 8 bread would "
                + "cost 2 emeralds."), notices);
        assertTrue(port.submitted.isEmpty());

        notices.clear();
        port.storeQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, sale);
        assertTrue(approvals.shown.isEmpty(), "No chat surrogate for a merchant result click");
        assertFalse(approvals.click(target, true)); assertTrue(port.submitted.isEmpty());

        actions.perform(target, new ProposedAction("sell_from_store", "", "",
                List.of(new ProposedAction.Item("diamond", 1)), List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals("Bob could not do that: the village has no diamond to spare.", notices.getLast());
    }

    @Test
    void anOrderIsForOneThingTheCrafterMakesJudgedFirstAndStartedOnlyWithConsent() {
        port.craft = Optional.of(new ResidentActionPort.CraftOffer("minecraft:emerald", List.of(
                new ResidentActionPort.CraftTerms("minecraft:shears", 1, 1, 0,
                        List.of(new ResidentActionPort.Stack("minecraft:iron_ingot", 2)), 1200),
                new ResidentActionPort.CraftTerms("minecraft:bucket", 1, 2, 3,
                        List.of(new ResidentActionPort.Stack("minecraft:iron_ingot", 3)), 2400)), Optional.empty()));
        com.google.gson.JsonArray makes = actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do")
                .getAsJsonObject("craft_to_order").getAsJsonArray("you_make");
        com.google.gson.JsonObject make = makes.get(0).getAsJsonObject();
        assertEquals("bucket", make.get("thing").getAsString(), "what it has the materials for is named first");
        assertEquals("shears", makes.get(1).getAsJsonObject().get("thing").getAsString());
        assertEquals("3 iron ingot", make.get("materials_for_one_lot").getAsString());
        assertEquals(2, make.get("about_minutes").getAsInt());

        port.craftQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, new ProposedAction("craft_to_order", "", "", List.of(new ProposedAction.Item("bucket", 1)),
                List.of(new ProposedAction.Item("emerald", 2))));
        assertEquals(new ResidentActionPort.Stack("minecraft:bucket", 1), port.quotedMade);
        assertEquals("offers to make 1 bucket for 2 emeralds", ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.click(target, true));
        assertEquals(Kind.CRAFT_TO_ORDER, port.submitted.getLast().kind());

        actions.perform(target, new ProposedAction("craft_to_order", "", "", List.of(new ProposedAction.Item("shield", 1)),
                List.of(new ProposedAction.Item("emerald", 2))));
        assertEquals("Bob could not do that: it does not make shield to order.", notices.getLast());

        port.craft = Optional.of(new ResidentActionPort.CraftOffer("minecraft:emerald", List.of(),
                Optional.of("village_needs_first")));
        assertEquals("the village's own needs come first", actions.menu(target).orElseThrow().context()
                .getAsJsonObject("you_cannot_do_now").get("craft_to_order").getAsString());
    }

    @Test
    void aHireIsForAWorkOnOfferWithinItsLongestTimePaidAndAgreedAndOutlivesTheTalk() {
        port.hire = Optional.of(new ResidentActionPort.HireOffer("minecraft:emerald",
                List.of(new ResidentActionPort.HireTerms("porter", 10, 1)), Map.of("guard", "not_armed"), 20));
        com.google.gson.JsonObject entry = actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do")
                .getAsJsonObject("hire");
        assertEquals("10 minutes for 1 emerald", entry.getAsJsonArray("works").get(0).getAsJsonObject()
                .get("wage").getAsString());
        assertEquals("it carries no weapon", entry.getAsJsonObject("not_for").get("guard").getAsString());

        actions.perform(target, new ProposedAction("hire", "guard", "10", List.of(),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals("Bob could not do that: it is not for hire as guard.", notices.getLast());
        actions.perform(target, new ProposedAction("hire", "porter", "30", List.of(),
                List.of(new ProposedAction.Item("emerald", 3))));
        assertEquals("Bob could not do that: it can be hired for at most 20 minutes now.", notices.getLast());

        port.hireQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, new ProposedAction("hire", "porter", "10 minutes", List.of(),
                List.of(new ProposedAction.Item("emerald", 1), new ProposedAction.Item("cobblestone", 32))));
        assertEquals("porter", port.quotedWork);
        assertEquals(10, port.quotedMinutes);
        assertEquals("offers to work as your porter for 10 minutes, for 1 emerald, 32 cobblestones",
                ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        assertTrue(approvals.click(target, true));
        ResidentActionPort.Ask hired = port.submitted.getLast();
        assertEquals(Kind.HIRE, hired.kind());
        assertEquals(10, hired.minutes());
        assertTrue(actions.keepsCompany(target));
        actions.ended(target);
        assertTrue(port.cancelled.isEmpty(), "a hire runs on when the talk ends");
    }

    @Test
    void aPlantingIsOfOneSaplingOrSeedTheirsForNothingOrTheStoresAtItsPrice() {
        port.store = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(
                new ResidentActionPort.Terms("minecraft:oak_sapling", 4, 1, 6),
                new ResidentActionPort.Terms("minecraft:bread", 4, 1, 20)), List.of()));
        com.google.gson.JsonObject plant = actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do")
                .getAsJsonObject("plant");
        assertEquals(1, plant.getAsJsonArray("shared_plants_available").size(), "bread is not planted");

        port.plantQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, new ProposedAction("plant", "", "", List.of(new ProposedAction.Item("oak sapling", 2)),
                List.of(new ProposedAction.Item("oak sapling", 1))));
        assertEquals("minecraft:oak_sapling", port.quotedPlant);
        assertEquals("offers to plant your 1 oak sapling where you were looking",
                ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        assertTrue(approvals.click(target, true));
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:oak_sapling", 1)),
                port.submitted.getLast().residentGives());

        actions.perform(target, new ProposedAction("plant", "", "", List.of(new ProposedAction.Item("oak sapling", 1)),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals("offers to plant 1 oak sapling where you were looking, for 1 emerald",
                ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        actions.perform(target, new ProposedAction("plant", "", "", List.of(new ProposedAction.Item("bread", 1)),
                List.of(new ProposedAction.Item("emerald", 1))));
        assertEquals("Bob could not do that: that is not something to plant.", notices.getLast());
    }

    @Test
    void aPlacingIsOfOneKindOfThePlayersOwnBlocksJudgedFirstAndAskedNothingMore() {
        assertTrue(actions.menu(target).orElseThrow().context().getAsJsonObject("you_can_do").get("place_blocks")
                .getAsString().startsWith("place up to 8 of one kind"));

        port.placeQuote = Optional.of(new ResidentActionPort.Quote(true, "", List.of(), List.of()));
        actions.perform(target, new ProposedAction("place_blocks", "", "", List.of(),
                List.of(new ProposedAction.Item("oak planks", 5))));
        assertEquals(new ResidentActionPort.Stack("minecraft:oak_planks", 5), port.quotedBlocks);
        assertEquals("offers to place your 5 oak planks in a line from where you were looking, the way you faced",
                ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        assertTrue(approvals.click(target, true));
        ResidentActionPort.Ask placing = port.submitted.getLast();
        assertEquals(Kind.PLACE_BLOCKS, placing.kind());
        assertEquals(List.of(), placing.residentGives());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:oak_planks", 5)), placing.playerGives());

        actions.perform(target, new ProposedAction("place_blocks", "", "", List.of(),
                List.of(new ProposedAction.Item("brick", 3))));
        assertEquals(new ResidentActionPort.Stack("minecraft:bricks", 3), port.quotedBlocks,
                "blocks named as the item of the same root are the block");
        assertEquals(new ResidentActionPort.Stack("minecraft:stone_bricks", 2),
                PaidErrands.blockForm(new ResidentActionPort.Stack("minecraft:stone_brick", 2)));
        assertEquals(new ResidentActionPort.Stack("minecraft:cobblestone", 2),
                PaidErrands.blockForm(new ResidentActionPort.Stack("minecraft:cobblestone", 2)));

        int submitted = port.submitted.size();
        actions.perform(target, new ProposedAction("place_blocks", "", "", List.of(),
                List.of(new ProposedAction.Item("oak planks", 9))));
        assertEquals("Bob could not do that: it places at most 8 blocks at a time.", notices.getLast());
        actions.perform(target, new ProposedAction("place_blocks", "", "", List.of(),
                List.of(new ProposedAction.Item("oak planks", 2), new ProposedAction.Item("cobblestone", 2))));
        assertEquals("Bob could not do that: a placing is of one kind of their blocks.", notices.getLast());

        port.placeQuote = Optional.of(new ResidentActionPort.Quote(false, "beside_door", List.of(), List.of()));
        actions.perform(target, new ProposedAction("place_blocks", "", "", List.of(),
                List.of(new ProposedAction.Item("torch", 1))));
        assertTrue(notices.getLast().contains("that is too close to a door"), notices.getLast());
        assertEquals(submitted, port.submitted.size(), "a refused placing is never put to the player");
    }

    @Test
    void theMenuCarriesTheResidentsPricesWhenItsOwnerKeepsThem() {
        assertFalse(actions.menu(target).orElseThrow().context().has("goods_prices"));

        port.prices = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", 3,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 3, 1, 2)), List.of()));

        assertEquals(3, actions.menu(target).orElseThrow().context().getAsJsonObject("goods_prices")
                .getAsJsonObject("trade").get("you_carry_to_pay_with").getAsInt());
    }

    @Test
    void anOfferCanBeDeclinedOrExpiresByTheOriginalUtcDeadline() {
        ProposedAction take = new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("emerald", 3)));
        actions.perform(target, take);
        assertEquals("asks you for 3 emeralds", ConversationActions.terms(approvals.shown.get(player).offer().ask()));
        assertTrue(approvals.click(target, false)); assertFalse(approvals.click(target, true));
        assertEquals("You declined the offer.", notices.getLast());
        actions.perform(target, take); approvals.now = approvals.now.plusSeconds(60);
        assertFalse(approvals.click(target, true)); assertTrue(port.submitted.isEmpty());
    }

    @Test
    void theSweepNoticesHowARequestEnded() {
        actions.perform(target, proposal("follow"));
        actions.sweep(target, 20);
        assertTrue(notices.isEmpty(), "a request still running says nothing");

        port.end(false, "called_to_duty");
        actions.sweep(target, 20);
        assertEquals(List.of("Bob stopped following you (on guard duty)."), notices);
        assertFalse(actions.keepsCompany(target));
        assertEquals("following them: stopped, on guard duty",
                actions.menu(target).orElseThrow().context().get("last_thing_you_did_for_them").getAsString());

        actions.perform(target, proposal("stay"));
        port.end(true, "expired");
        actions.sweep(target, 20);
        assertEquals("Bob is no longer waiting here for you.", notices.getLast());

        actions.perform(target, new ProposedAction("give", "", "", List.of(new ProposedAction.Item("bread", 1)), List.of()));
        port.end(true, "exchange_completed");
        int before = notices.size();
        actions.sweep(target, 20);
        assertEquals(before, notices.size(), "a finished errand the player watched needs no line");
    }

    @Test
    void stopCancelsTheRunningRequestWithoutANotice() {
        actions.perform(target, proposal("follow"));
        UUID running = port.lastId;

        actions.perform(target, proposal("stop"));

        assertEquals(List.of(running), port.cancelled);
        assertTrue(notices.isEmpty());
        assertFalse(actions.keepsCompany(target));
        actions.perform(target, proposal("stop"));
        assertEquals("Bob could not do that: there was nothing to stop.", notices.getLast());
    }

    @Test
    void theEndOfTheConversationEndsFollowingAndGuardingButNotAnErrand() {
        actions.perform(target, proposal("follow"));
        UUID following = port.lastId;
        actions.ended(target);
        assertEquals(List.of(following), port.cancelled);

        actions.perform(target, proposal("stay"));
        actions.ended(target);
        assertEquals(List.of(following), port.cancelled, "a resident asked to wait keeps waiting");
        assertFalse(actions.keepsCompany(target));
    }

    @Test
    void anErrandThatOutlivesItsConversationIsWatchedOnlyUntilItsEndIsLogged() {
        actions.perform(target, proposal("stay"));
        UUID waiting = port.lastId;
        actions.ended(target);
        logged.clear();

        actions.sweepErrands();
        assertTrue(logged.isEmpty(), "still running: nothing to say");

        port.end(true, "expired");
        actions.sweepErrands();
        actions.sweepErrands();

        assertEquals(List.of("Resident request: kind=stay outcome=ended code=expired player=" + player + " actor="
                + target.actorId()), logged, "logged once");
        assertTrue(port.cancelled.isEmpty(), "watching cancels nothing");
        assertTrue(notices.isEmpty(), "and tells nobody: the talk is over");
        assertEquals(2, port.progressReads.getOrDefault(waiting, 0), "it is not asked about again once ended");
    }

    @Test
    void anErrandLeftRunningIsTakenUpByTheNextTalkSoItsResidentCanNameAndStopIt() {
        actions.perform(target, proposal("stay"));
        UUID errand = port.lastId;
        actions.ended(target);
        port.running = Optional.of(new ResidentActionPort.Running(errand, Kind.STAY, true));
        logged.clear();

        ActionMenu menu = actions.menu(target).orElseThrow();

        assertEquals("an errand from before this talk (stay)",
                menu.context().getAsJsonObject("owner_request_in_progress").get("intent").getAsString());
        assertFalse(actions.keepsCompany(target), "an errand from an earlier talk keeps nobody company");
        actions.perform(target, proposal("stop"));
        assertEquals(List.of(errand), port.cancelled);
        actions.sweepErrands();
        assertEquals(List.of("Resident request: kind=stay outcome=stopped code=asked_to_stop player=" + player
                + " actor=" + target.actorId()), logged, "taken up, it is no longer watched as an errand too");
        assertTrue(notices.isEmpty());
    }

    @Test
    void aTakenUpErrandThatEndsTellsThisPlayerNothingAndAnotherPluginsRequestIsNotTakenUp() {
        actions.perform(target, proposal("stay"));
        UUID errand = port.lastId;
        actions.ended(target);
        port.running = Optional.of(new ResidentActionPort.Running(errand, Kind.STAY, true));
        actions.menu(target);
        port.end(true, "expired");

        actions.sweep(target, 20);

        assertTrue(notices.isEmpty(), "it was not this player's errand");
        assertEquals("an errand from before this talk (stay): over", actions.menu(target).orElseThrow().context()
                .get("last_thing_you_did_for_them").getAsString());

        actions.ended(target);
        port.running = Optional.of(new ResidentActionPort.Running(UUID.randomUUID(), Kind.FOLLOW, false));
        assertFalse(actions.menu(target).orElseThrow().context().has("owner_request_in_progress"));
    }

    @Test
    void anErrandWhoseRequestIsNoLongerKnownIsLoggedAsForgotten() {
        actions.perform(target, proposal("stay"));
        actions.ended(target);
        logged.clear();
        port.progress.clear();

        actions.sweepErrands();

        assertEquals(List.of("Resident request: kind=stay outcome=forgotten code=request_not_found player=" + player
                + " actor=" + target.actorId()), logged);
    }

    @Test
    void everyRequestLeavesAnOperatorLineWithNoWordsOrItems() {
        actions.perform(target, proposal("follow"));
        port.end(false, "player_lost");
        actions.sweep(target, 20);
        port.refusal = "asleep";
        actions.perform(target, proposal("stay"));
        port.refusal = null;
        actions.perform(target, new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                List.of(new ProposedAction.Item("emerald", 1))));
        approvals.click(target, false);
        actions.perform(target, proposal("go_to"));
        actions.perform(target, proposal("follow"));
        actions.ended(target);

        String ids = " player=" + player + " actor=" + target.actorId();
        assertEquals(List.of(
                "Resident request: kind=follow outcome=accepted code=accepted" + ids,
                "Resident request: kind=follow outcome=failed code=player_lost" + ids,
                "Resident request: kind=stay outcome=refused code=asleep" + ids,
                "Resident request: kind=trade outcome=refused code=merchant_unavailable" + ids,
                "Resident request: kind=none outcome=unresolved code=go_to" + ids,
                "Resident request: kind=follow outcome=accepted code=accepted" + ids,
                "Resident request: kind=follow outcome=cancelled code=conversation_ended" + ids), logged);
        assertFalse(String.join(" ", logged).contains("bread"));
    }

    @Test
    void paidInformationUsesTheCodePriceAndOnlyAnAcknowledgedDurableReceiptReleasesIt() {
        UUID about = UUID.randomUUID();
        var information = new PaidTalk.Offer(about, "Rowan", 2, 3, java.time.Instant.EPOCH);
        actions.perform(target, new ProposedAction("take", "", "Rowan", List.of(),
                List.of(new ProposedAction.Item("emerald", 9))), List.of(information));
        assertTrue(port.submitted.isEmpty());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 3)),
                approvals.shown.get(player).offer().ask().playerGives());
        assertTrue(approvals.click(target, true));
        assertTrue(approvals.recalled(target).isEmpty(), "Admission is not payment");
        port.end(true, "exchange_completed"); approvals.recovery.sweep();
        assertEquals(1, approvals.recalled(target).size()); assertEquals(List.of(port.lastId), soldBy);
        approvals.recovery.sweep(); assertEquals(1, soldBy.size());
        actions.ended(target);
        assertEquals(1, approvals.recalled(target).size(), "The receipt survives the conversation");
    }

    @Test
    void aTakeThatNamesSomebodyNotOnOfferIsRefusedSoNobodyPaysForNothing() {
        actions.perform(target, new ProposedAction("take", "", "Hilda", List.of(),
                List.of(new ProposedAction.Item("emerald", 2))), List.of(new PaidTalk.Offer(UUID.randomUUID(), "Ana", 1, 2, java.time.Instant.EPOCH)));

        assertEquals(List.of("Bob could not do that: it has nothing to tell of Hilda for pay."), notices);
        assertFalse(approvals.click(target, true), "nothing waits for the player's consent");
        assertTrue(port.submitted.isEmpty());
        notices.clear();
        actions.perform(target, new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("emerald",
                2))), List.of(new PaidTalk.Offer(UUID.randomUUID(), "Ana", 1, 2, java.time.Instant.EPOCH)));
        assertEquals("Ana", approvals.shown.get(player).offer().information().orElseThrow().name());
    }

    @Test
    void anUnknownOrFailedHandOverStaysUnresolvedAndCannotBeSoldAgain() {
        UUID about = UUID.randomUUID();
        var information = new PaidTalk.Offer(about, "Rowan", 1, 2, java.time.Instant.EPOCH);
        var ask = new ProposedAction("take", "", "Rowan", List.of(), List.of());
        actions.perform(target, ask, List.of(information)); assertTrue(approvals.click(target, true));
        port.end(false, "item_not_carried"); approvals.recovery.sweep();
        assertTrue(approvals.recalled(target).isEmpty()); assertTrue(sold.isEmpty());
        actions.perform(target, ask, List.of(information)); assertFalse(approvals.click(target, true));
        assertEquals(1, port.decisionCalls, "No second payment while the original outcome needs review");
    }

    private static ProposedAction proposal(String action) {
        return new ProposedAction(action, "", "", List.of(), List.of());
    }

}
