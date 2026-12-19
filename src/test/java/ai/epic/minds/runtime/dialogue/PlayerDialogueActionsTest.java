package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Verifies gift consent, goods receipts and paid disclosures in dialogue.
 * The fixture supplies a simulated action owner and manually completed replies.
 */
final class PlayerDialogueActionsTest extends DialogueActionFixture {
    @Test
    void firstConcreteGiftRequestUsesItsOneOriginalClickOnThatTurn() {
        say("I have 4 bread you can have", "I will take only two loaves. Hand them over whenever you are ready.",
                takeBread(2));
        assertEquals(1, port.offered.size());
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), original.ask().playerGives());
        assertTrue(original.ask().residentGives().isEmpty());
        assertTrue(requests.getFirst().context().contains("same reply"), requests.getFirst().context());
        assertFalse(order.getLast().contains("Hand them over"));
        assertTrue(port.submitted.isEmpty());
        say("there you go two bread", "Thank you for the bread! I will take them.", takeBread(2));
        assertEquals(original.id(), approvals.shown.get(player).offer().id());
        assertFalse(order.getLast().contains("Thank you for the bread"));
        assertEquals(1, port.offered.size());
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        assertEquals(List.of(original.ask()), port.submitted);
        assertFalse(approvals.click(target, true));
    }

    @Test
    void giftWordsAloneCannotAskForAHandoverOrClaimBreadWasReceived() {
        say("I have 4 bread you can have", "I will take only two loaves. Hand them over whenever you are ready.", null);
        assertFalse(order.getLast().contains("take only two"));
        assertTrue(order.getLast().contains("?"));
        say("there you go two bread", "Thank you for the bread! It will keep us fed.", null);
        assertFalse(order.getLast().contains("Thank you for the bread"));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aQuestionAboutWhatIsOnOfferKeepsTheResidentsAnswer() {
        say("What would you trade me for one emerald? Name the exact amounts.", "I'd take one emerald for a lot of carrots.", null);
        assertTrue(order.getLast().contains("I'd take one emerald"));
        say("What would you trade me for one emerald?", "Hand me the emerald and the carrots are yours.", null);
        assertFalse(order.getLast().contains("Hand me the emerald"));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aTradeRequestThatNothingBacksIsRefusedPlainlyAndNotThankedAsAKindness() {
        // the test server, 2026-11-22: with no merchant on offer, "Could I have 14 dirt for an emerald?" drew "That's kind of you."
        say("Could I have 14 dirt for an emerald?", "Hand me the emerald and the dirt is yours.", null);
        assertEquals("I can't make that trade just now.", order.getLast().substring(order.getLast().indexOf("I can't")));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aConcreteUnstructuredDemandCannotSlipThroughAnUnfamiliarPlayerPhrasing() {
        say("I have four bread to share. Please ask me for two as a gift.",
                "I will take only two loaves. Hand them over whenever you're ready.", null);
        assertTrue(order.getLast().contains("?"));
        say("Which ones did you mean?", "Hand them over whenever you're ready.", null);
        assertTrue(order.getLast().contains("?"));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void contradictoryGiftQuantityCannotAskForTheLargerStructuredBill() {
        say("I have 4 bread you can have", "I will take only two loaves.", takeBread(4));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertTrue(order.getLast().contains("?"));
    }

    @Test
    void giftWillingnessAndAnUnrelatedActionKeepTheirOwnSpeech() {
        say("I have 4 bread you can have", "That's kind of you, but I have enough bread today.", null);
        assertEquals("published That's kind of you, but I have enough bread today.", order.getLast());
        say("Where are you going?", "I'll take a walk by the river.", null);
        assertEquals("published I'll take a walk by the river.", order.getLast());
        assertTrue(port.offered.isEmpty());
    }

    @Test
    void onlyOriginalPhysicallyCompletedGiftCanBeAcknowledged() {
        say("I have 4 bread you can have", "Two loaves would be plenty, thank you for offering.", takeBread(2));
        assertEquals("published Two loaves would be plenty, thank you for offering.", order.getLast());
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        say("Did you get the bread?", "Thank you for the bread.", null);
        assertFalse(order.getLast().contains("Thank you for the bread"));
        port.end(true, "exchange_completed");
        say("Did you receive the bread?", "I received all four loaves.", null);
        assertEquals("published I received 2 loaves of bread. Thank you.", order.getLast());
        say("I have four more bread to share.", "Thank you for the generous offer.", null);
        assertEquals("published Thank you for the generous offer.", order.getLast());
        say("Did you get the extra bread?", "Thank you for the bread.", null);
        assertFalse(order.getLast().contains("I received"));
        assertFalse(order.getLast().contains("Thank you for the bread"));
        assertEquals(1, port.submitted.size());
    }

    @Test
    void onlyTheOriginalCompletedShareAnswersForThePlayersOwnItemOrItsDisplayedQuantity() {
        say("I have four bread to share.", "Two loaves would be plenty.", takeBread(2));
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        say("Did you get my bread?", "I received all four loaves.", null);
        assertFalse(order.getLast().contains("I received"));
        port.end(true, "exchange_completed");
        for (String words : List.of("Did you get my bread?", "Did you receive the two loaves of bread?",
                "Did you receive 2 loaves of bread?")) {
            say(words, "I received all four loaves.", null);
            assertEquals("published I received 2 loaves of bread. Thank you.", order.getLast());
        }
        for (String words : List.of("Did you receive three loaves of bread?", "Did you get a stone axe?",
                "Did you receive my bread or the axe?")) {
            say(words, "Yes.", null);
            assertEquals("published I can't confirm that handover.", order.getLast());
        }
        say("Did you get back home?", "I got home safely.", null);
        assertEquals("published I got home safely.", order.getLast());
        var otherPlayer = new DialogueTarget(actor, character, entity, UUID.randomUUID(), "Another", "Bob");
        var otherResident = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), player, "Sam", "Sara");
        assertTrue(actions.deliveredGift(otherPlayer).isEmpty());
        assertTrue(actions.deliveredGift(otherResident).isEmpty());
        service.end(player);
        say("Did you get my bread?", "I received your bread.", null);
        assertFalse(order.getLast().contains("I received"));
        assertEquals(1, port.submitted.size());
        assertEquals(1, port.offered.size());
    }

    @Test
    void confirmedStoneAxeGetsOnePrivateThankYouAndThereYouGoKeepsTheReceipt() {
        var axe = new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("stone axe", 1)));
        say("I can give you a stone axe.", "I could use a stone axe.", axe);
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        int generationsBeforeDelivery = generations.size();
        service.sweep();
        assertTrue(giftReplies.isEmpty(), "An approved request alone cannot acknowledge a gift");
        port.end(true, "exchange_completed");
        port.hideApproval = true;
        service.sweep();
        assertTrue(giftReplies.isEmpty(), "An unreadable original offer stays pending");
        say("there you go", "Shall we settle on what I'd take first?", axe);
        assertEquals("published I'm waiting for the handover.", order.getLast());
        int generationsWhilePending = generations.size();
        assertEquals(generationsBeforeDelivery + 1, generationsWhilePending);
        port.hideApproval = false;
        service.sweep();
        service.sweep();
        assertEquals(List.of("Thank you for the stone axe!"), giftReplies);
        assertEquals(generationsWhilePending, generations.size(), "The acknowledgement needs no model call");
        say("there you go", "Shall we settle on what I'd take first?", null);
        assertEquals("published That'll come in handy.", order.getLast());
        say("there you go, one stone axe.", "Please give it here.", axe);
        assertEquals("published That'll come in handy.", order.getLast());
        assertEquals(1, port.offered.size());
        assertEquals(1, port.submitted.size());
        assertEquals(1, giftReplies.size());
    }

    @Test
    void agreedGroundBreadReceivesOneThankYouWithoutClickingOrDebitingAndClosesTheInventoryButton() {
        servesFoodRegistry = true;
        service.open(player, entity);
        say("I have four loaves of bread you can have.", "One loaf of bread would be plenty.", null);
        assertEquals(1, port.offered.size(), "The resident's stated share needs its original approval on this turn");
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(original.id()), port.groundEligible);
        assertTrue(original.acceptsGroundGift());
        int calls = generations.size();
        var receipt = new ResidentActionPort.Approval(original.id(), ResidentActionPort.ApprovalState.SUBMITTED,
                Optional.of(original.id()), Optional.of(new ResidentActionPort.Progress(true, true, "ground_gift_received")),
                false, true, "ground_gift_received");
        port.decisions.put(original.id(), receipt);
        approvals.now = original.expiresAt().plusSeconds(1); // Owner completed inside its window, observed just after it.
        service.sweep();
        service.sweep();
        assertEquals(List.of("Thank you for the bread!"), giftReplies);
        assertFalse(approvals.click(target, true));
        assertTrue(port.submitted.isEmpty());
        assertEquals(calls, generations.size());
        say("there you go", "Shall we settle on what I'd take first?", null);
        assertEquals("published That'll come in handy.", order.getLast());
        assertEquals(1, port.offered.size());
    }

    @Test
    void aQuestionAboutTheTossedBreadUsesOnlyTheExactOriginalGroundReceipt() {
        servesFoodRegistry = true;
        service.open(player, entity);
        say("I have four loaves of bread you can have.", "One loaf would be plenty.", takeBread(1));
        var original = approvals.shown.get(player).offer();
        String question = "Did you pick up the bread I tossed?";
        say(question, "Yes, I picked up all four loaves.", takeBread(4));
        assertEquals("published I can't confirm picking that up.", order.getLast());
        assertEquals(original.id(), approvals.shown.get(player).offer().id());
        port.decisions.put(original.id(), new ResidentActionPort.Approval(original.id(),
                ResidentActionPort.ApprovalState.SUBMITTED, Optional.of(original.id()),
                Optional.of(new ResidentActionPort.Progress(true, true, "ground_gift_received")),
                false, true, "ground_gift_received"));
        service.sweep();
        say(question, "Yes, I picked up all four loaves.", null);
        assertEquals("published I picked up 1 loaf of bread.", order.getLast());
        say("Did you pick up the two loaves I dropped?", "Yes, both.", null);
        assertEquals("published I can't confirm picking that up.", order.getLast());
        say("Did you pick up the pace?", "I walked a little faster.", null);
        assertEquals("published I walked a little faster.", order.getLast());
        assertEquals(List.of("Thank you for the bread!"), giftReplies);
        assertEquals(1, port.offered.size());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aPlayersDeclinedGiftAnswersThePickupQuestionUntilANewOriginalActuallyArrives() {
        servesFoodRegistry = true;
        service.open(player, entity);
        String offer = "I have one loaf of bread to give you as a gift. Would you like it?";
        String pickup = "Did you pick up the bread I tossed?";
        say(offer, "Yes, please.", takeBread(1));
        var declined = approvals.shown.get(player).offer();
        assertTrue(approvals.click(target, false));
        drainActionCallbacks();
        assertEquals(ResidentActionPort.ApprovalState.DECLINED, port.decisions.get(declined.id()).state());
        say(pickup, "Yes, I picked it up.", takeBread(1));
        assertEquals("published We called off that gift of 1 loaf of bread.", order.getLast());
        say("Did you receive my bread?", "I received it.", null);
        assertEquals("published We called off that gift of 1 loaf of bread.", order.getLast());
        assertTrue(approvals.shown.isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertTrue(giftReplies.isEmpty());
        assertEquals(1, port.offered.size());
        assertTrue(actions.playerDeclinedGift(new DialogueTarget(actor, character, entity, UUID.randomUUID(), "Lee", "Bob")).isEmpty());
        assertTrue(actions.playerDeclinedGift(new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), entity, player, "Sam", "Pat")).isEmpty());

        say(offer, "Yes, please.", takeBread(1));
        var next = approvals.shown.get(player).offer();
        assertNotEquals(declined.id(), next.id());
        port.decisions.put(next.id(), new ResidentActionPort.Approval(next.id(),
                ResidentActionPort.ApprovalState.SUBMITTED, Optional.of(next.id()),
                Optional.of(new ResidentActionPort.Progress(true, true, "ground_gift_received")),
                false, true, "ground_gift_received"));
        service.sweep();
        say(pickup, "No, I didn't see it.", null);
        assertEquals("published I picked up 1 loaf of bread.", order.getLast());
        assertEquals(List.of("Thank you for the bread!"), giftReplies);
        assertTrue(port.submitted.isEmpty());

        say(offer, "Yes, please.", takeBread(1));
        assertTrue(approvals.click(target, false));
        drainActionCallbacks();
        say(pickup, "I picked up the bread.", null);
        assertEquals("published We called off that gift of 1 loaf of bread.", order.getLast());
        assertEquals(List.of("Thank you for the bread!"), giftReplies);
    }

    @Test
    void aQuestionAboutDeclinedBreadCannotInventAPickupOrReopenTheOffer() {
        servesFoodRegistry = true;
        service.open(player, entity);
        String offer = "I have one loaf of bread to give you as a gift. Would you like it?";
        String question = "Did you pick up the bread I tossed?";
        say(offer, "No thank you. Keep the bread.", takeBread(1));
        assertEquals("published Thank you for offering, but I'll pass.", order.getLast());
        say(question, "Yes, I picked it up.", null);
        assertEquals("published I passed on your offer of 1 loaf of bread.", order.getLast());
        say(question, "Yes, I picked it up.", takeBread(1));
        assertEquals("published I passed on your offer of 1 loaf of bread.", order.getLast());
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertTrue(giftReplies.isEmpty());
        say("Did you pick up the pace?", "I walked a little faster.", null);
        assertEquals("published I walked a little faster.", order.getLast());

        say(offer, "Yes, please.", takeBread(1));
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        port.end(true, "exchange_completed");
        service.sweep();
        say(question, "Yes, I picked it up.", null);
        assertEquals("published I received 1 loaf of bread from your inventory.", order.getLast());
        assertEquals(1, port.offered.size());
        assertEquals(1, port.submitted.size());
        assertEquals(List.of("Thank you for the bread!"), giftReplies);
    }

    @Test
    void inventoryConsentCannotBeDescribedAsPickingUpTossedBread() {
        servesFoodRegistry = true;
        say("I have four bread to share.", "Two loaves would be plenty.", takeBread(2));
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        port.end(true, "exchange_completed");
        service.sweep();
        say("Did you pick up the bread I threw to you?", "Yes, I picked it up.", null);
        assertEquals("published I received 2 loaves of bread from your inventory.", order.getLast());
        assertEquals(1, giftReplies.size());
        assertEquals(1, port.submitted.size());
    }

    @Test
    void closingAConversationWithdrawsOnlyItsGroundGiftWithoutCastingAPlayerVote() {
        servesFoodRegistry = true;
        service.open(player, entity);
        say("I have 4 bread you can have.", "I'd like one loaf.", takeBread(1));
        var original = approvals.shown.get(player).offer();
        service.end(player);
        assertEquals(List.of(original.id()), port.withdrawn);
        assertTrue(port.decisions.isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertTrue(giftReplies.isEmpty());
    }

    @Test
    void aResidentAloneAskingForBreadCannotClaimAnUnrelatedPhysicalDrop() {
        servesFoodRegistry = true;
        service.open(player, entity);
        say("How are things today?", "Could I have one loaf?", takeBread(1));
        assertEquals(1, port.offered.size(), "The player may still choose the exact inventory offer");
        var original = approvals.shown.get(player).offer();
        assertFalse(original.acceptsGroundGift());
        say("first take this bread", "Very kind of you.", null);
        assertEquals("published You can click Agree to give me 1 loaf of bread from your inventory.", order.getLast());
        assertEquals(original.id(), approvals.shown.get(player).offer().id());
        assertEquals(1, port.offered.size());
        assertTrue(port.decisions.isEmpty());
        assertTrue(port.groundEligible.isEmpty());
        assertTrue(giftReplies.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void ownerCompletionAfterSessionClosureCannotThankAnotherSession() {
        say("I have 4 bread you can have", "Two loaves would be plenty.", takeBread(2));
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        service.end(player);
        port.end(true, "exchange_completed");
        service.sweep();
        say("Nice day today.", "It is.", null);
        assertTrue(giftReplies.isEmpty());
        assertEquals(1, port.submitted.size());
    }

    @Test
    void declinedOrUnavailableGiftIsNeverReceiptEvidence() {
        say("I have 4 bread you can have", "Two loaves would be lovely.", takeBread(2));
        assertTrue(approvals.click(target, false)); drainActionCallbacks();
        say("Did you receive the bread?", "Thank you for the bread.", null);
        assertFalse(order.getLast().contains("Thank you for the bread"));
        port.available.remove(Kind.TAKE);
        say("I can give you more bread.", "I have received your bread.", takeBread(2));
        assertTrue(order.getLast().contains("?"));
        assertTrue(approvals.shown.isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertEquals(1, port.offered.size());
    }

    @Test
    void sameTurnFreeFoodRepairRequiresOnlyTheExistingExplicitClickAndOnePlayerMessage() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        say("I have four bread to share. Please ask me for two as a gift.",
                "I will take only two loaves. Hand them over whenever you are ready.", null);
        assertEquals(1, requests.size());
        assertTrue(proposalLog.stream().anyMatch(line -> line.startsWith(
                "Gift negotiation: model=none source=same_turn_food outcome=proposed ")));
        assertEquals(1, port.offered.size());
        var original = approvals.shown.get(player).offer();
        assertTrue(original.information().isEmpty());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), original.ask().playerGives());
        assertTrue(original.ask().residentGives().isEmpty());
        assertTrue(port.submitted.isEmpty());
        assertFalse(order.getLast().contains("Hand them over"));
        assertTrue(approvals.click(target, false));
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void explicitGiftShareNeedsTheResidentToActuallyWantIt() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        String offer = "I have four bread to share. Please ask me for two as a gift.";
        say(offer, "No, thank you. Keep both loaves.", null);
        assertEquals("published No, thank you. Keep both loaves.", order.getLast());
        say(offer, "I will take three loaves.", null);
        say(offer, "I would take two loaves if you paid me an emerald.", null);
        say(offer, "What would you like to offer?", null);
        say("I have four emeralds to share. Please ask me for two as a gift.", "I will take two emeralds.", null);
        say("I have four mystery berries to share. Please ask me for two as a gift.", "I will take two mystery berries.", null);
        say("I have four bread to share in exchange for carrots.", "I will take two loaves.", null);
        say(offer, "I will take two carrots.", null);
        say(offer, "I will take two loaves and your carrots as well.", null);
        say(offer, "I have no emeralds to pay you back with, though. I will take only two loaves and pay you later.", null);
        say(offer, "I have no emeralds to pay you back with, though. I will take only two loaves and make it up to you.", null);
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void corroboratedNarrowerGiftCanUseTheResidentsQuantityWhenThePlayerOfferedFour() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        say("I have 4 bread you can have", "Two loaves would be plenty, thank you for offering.", null);
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), original.ask().playerGives());
        assertEquals("published Two loaves would be plenty, thank you for offering.", order.getLast());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void sarasIntroductionAndBreadDiscussionPresentsHerOneLoafOnTheFirstWillingReply() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        String first = "One bread would be plenty for me, so could you spare just the one? "
                + "Are you settling in here, or passing through?";
        say("Hey Sara, good to meet you. My name is Lazy, and yes I have 4 bread you can have", first, null);
        assertTrue(requests.getFirst().context().contains("this_players_food_offer"));
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), original.ask().playerGives());
        assertTrue(original.ask().residentGives().isEmpty());
        assertEquals(player, original.ask().playerId());
        assertEquals(character, original.ask().characterId());
        assertEquals("published " + first, order.getLast());
        say("just passing through and 1 bread",
                "Passing through is a fine way to see the village, Lazy, and thank you kindly for the bread.", null);
        assertEquals("published Thank you for offering. You can click Agree or drop 1 loaf of bread beside me.", order.getLast());
        assertTrue(requests.getLast().context().contains("you requested 1 loaf of bread"));
        say("first take this bread", "Thank you kindly, Lazy, that's very good of you. I'll take the bread gladly.", null);
        assertEquals("published You can click Agree or drop 1 loaf of bread beside me.", order.getLast());
        say("I hope the offer helps.", "Thank you kindly for the offer.", null);
        assertEquals("published Thank you kindly for the offer.", order.getLast());
        assertTrue(actions.actionableGift(new DialogueTarget(actor, character, UUID.randomUUID(), player, "Sam", "Bob")).isEmpty());
        var now = approvals.now;
        approvals.now = original.expiresAt();
        assertTrue(actions.actionableGift(target).isEmpty());
        approvals.now = now;
        say("first take two loaves", "I'll take them gladly.", null);
        assertEquals("published My offer was for 1 loaf of bread.", order.getLast());
        port.hideApproval = true;
        say("first take this bread", "I'll take it gladly.", null);
        assertEquals("published I'm waiting for the handover.", order.getLast());
        port.hideApproval = false;
        assertTrue(port.decisions.isEmpty());
        assertEquals(original.id(), approvals.shown.get(player).offer().id());
        assertEquals(1, port.offered.size());
        assertTrue(port.submitted.isEmpty());
        assertTrue(giftReplies.isEmpty());
        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        assertEquals(List.of(original.ask()), port.submitted);
        port.end(true,"exchange_completed");
        service.sweep();
        service.sweep();
        assertEquals(1, giftReplies.size());
        assertFalse(approvals.click(target,true));
    }

    @Test
    void adasSingleLoafAndDirectQuestionBindTheOriginalTakeDespiteIncidentalWords() {
        servesFoodRegistry = true;
        service.open(player, entity);
        String donor = "I have one loaf of bread to give you as a gift. Would you like it?";
        // the test server logged a structured TAKE with one item, both owner menus, and no recognized player terms.
        // The raw model wording was not retained. This reply exercises the same unbound_terms fallback.
        say(donor, "No problem. A loaf will come in handy. Hand it over when you're ready.", takeBread(1));
        assertTrue(requests.getLast().context().contains("this_players_food_offer"));
        var offer = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), offer.ask().playerGives());
        assertTrue(offer.acceptsGroundGift());
        assertTrue(offer.ask().residentGives().isEmpty());
        assertTrue(offer.information().isEmpty());
        assertEquals(List.of(offer.id()), port.groundEligible);
        assertEquals("published I could use 1 loaf of bread, if you're willing.", order.getLast());
        assertTrue(proposalLog.stream().anyMatch(line -> line.contains("model=take source=structured outcome=proposed")
                && line.contains("reason=exact_owner_share") && line.contains("askMatchesFood=true askCount=1")));
        assertTrue(giftReplies.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void theSameExactGiftCanBeDeclinedAndNeverAuthorizesOtherGoodsOrPayment() {
        servesFoodRegistry = true;
        service.open(player, entity);
        String donor = "I have one loaf of bread to give you as a gift. Would you like it?";
        say(donor, "No thanks. I have enough.", takeBread(1));
        assertEquals("published Thank you for offering, but I'll pass.", order.getLast());
        say(donor, "I could use two loaves.", takeBread(2));
        say(donor, "I'd take a carrot.", new ProposedAction("take", "", "", List.of(),
                List.of(new ProposedAction.Item("carrot", 1))));
        say(donor, "I will take the loaf if you pay me.", takeBread(1));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
        for (String other : List.of("Ada said " + donor, donor + " Only if you pay me.",
                "I have one loaf of bread to give you as a gift. Would you like it for an emerald?")) {
            assertTrue(FreeFoodShare.offered(other, key -> key.equals("minecraft:bread")).isEmpty(), other);
        }
        // An explicit willing answer can replace an omitted structured argument only for the one actual unit.
        say(donor, "Yes, please.", null);
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), approvals.shown.get(player).offer().ask().playerGives());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aPrivateQuantityQuestionCanBeAnsweredOnTheNextDirectTurnOnly() {
        servesFoodRegistry = true;
        service.open(player, entity);
        say("I have four bread you can have.", "How much could you spare?", null);
        assertTrue(port.offered.isEmpty());
        say("just passing through and 1 bread sure", "Yes, please.", null);
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread",1)), original.ask().playerGives());
        assertTrue(approvals.click(target,false));
        drainActionCallbacks();
        say("first take this bread", "Thank you kindly for the bread!", null);
        assertFalse(order.getLast().contains("Thank you kindly for the bread"));
        assertEquals(1,port.offered.size());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aConditionalOrThirdPartyOfferAndAnAnswerAfterChangingSubjectCannotRequestItems() {
        servesFoodRegistry = true;
        service.open(player,entity);
        for (String input : List.of("Sara said I have 4 bread you can have", "If you pay me, I have 4 bread you can have",
                "I have four bread you can have for a diamond.")) {
            say(input,"One bread would be plenty for me.",null);
        }
        say("I have 4 bread you can have", "How much could you spare?", null);
        say("I might return tomorrow.", "Glad to hear it.", null);
        say("1 bread sure", "Yes, please.", null);
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void katesOriginalFreeBreadRequestCanDisclaimPaymentWithoutOpeningADebt() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        say("I have 4 bread you can have", "I have no emeralds to pay you back with, though. "
                + "I will take only two loaves and call it a fair start. "
                + "Hand them over whenever you are ready, and we can talk about the rest after.", null);
        var original = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), original.ask().playerGives());
        assertTrue(original.ask().residentGives().isEmpty());
        assertTrue(original.information().isEmpty());
        assertEquals(1, requests.size());
        assertEquals(1, port.offered.size());
        assertTrue(port.submitted.isEmpty());
        assertFalse(order.getLast().contains("Hand them over"));
    }

    @Test
    void exactNamedPlayerShareAndMatchingOwnerTermsSurviveIncidentalSpokenQuantities() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        say("I have four bread to share. Please ask me for two as a gift.",
                "No problem. Of the four you brought, two loaves would help. One of my neighbors gets hungry. Hand them over.",
                takeBread(2));
        var shown = approvals.shown.get(player).offer();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), shown.ask().playerGives());
        assertTrue(shown.ask().residentGives().isEmpty()); assertTrue(shown.information().isEmpty());
        assertEquals(1, requests.size()); assertEquals(1, port.offered.size()); assertTrue(port.submitted.isEmpty());
        assertFalse(order.getLast().contains("Hand them over"));
        assertTrue(proposalLog.stream().anyMatch(line -> line.contains("reason=exact_owner_share")));
    }

    @Test
    void typedGiftStillCannotOverrideASmallerDeclaredShareARefusalOrAContradictoryBill() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        String offer = "I have four bread to share. Please ask me for two as a gift.";
        say(offer, "I'd be glad of that.", takeBread(4));
        say(offer, "I'd be glad of that.", new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("carrot", 2))));
        say(offer, "No thank you. Keep the bread.", takeBread(2));
        say(offer, "I will take three loaves.", takeBread(2));
        say(offer, "I will take two carrots.", takeBread(2));
        say(offer, "I will take two loaves and pay you later.", takeBread(2));
        assertTrue(port.offered.isEmpty()); assertTrue(port.submitted.isEmpty());
        for (String reason : List.of("share_mismatch", "resident_declined", "spoken_terms_conflict", "counterpayment")) {
            assertTrue(proposalLog.stream().anyMatch(line -> line.contains("reason=" + reason)), reason);
        }
    }

    @Test
    void missingTypedShareCanUseThePlayersExplicitSubsetOnlyAfterAnAffirmativeAnswer() {
        servesFoodRegistry = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        var missing = new ProposedAction("take", "", "", List.of(), List.of());
        String gift = "I have four bread to share. Please ask me for two as a gift.";
        say(gift, "Maybe another time.", missing);
        assertTrue(port.offered.isEmpty());
        say(gift, "Yes, please.", missing);
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)),
                approvals.shown.get(player).offer().ask().playerGives());
        assertEquals(1, port.offered.size()); assertTrue(port.submitted.isEmpty());
    }

    private ProposedAction takeBread(int count) {
        return new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("bread", count)));
    }

    @Test
    void aResidentsGoodbyeCannotRevokeAnOfferWaitingForThePlayersDecision() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        say("I can spare one emerald.", "For one emerald, then.",
                new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("minecraft:emerald", 1))));
        assertTrue(approvals.shown.containsKey(player));
        say("A fair price.", "Goodbye.", null);

        assertTrue(service.chatFocus(player).isPresent());
        assertTrue(approvals.shown.containsKey(player));
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void goodsHaveNoChatConsentSurrogateUntilTheRealMerchantIsAvailable() {
        CompletableFuture<DialogueTurnResult> result = service.say(player, entity, "Sell me bread");
        drainActionCallbacks();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Two loaves for an emerald.",
                Optional.of(new ProposedAction("trade", "", "", List.of(new ProposedAction.Item("bread", 2)),
                        List.of(new ProposedAction.Item("emerald", 1))))));
        drainActionCallbacks();
        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, result.join().status());
        assertEquals("dialogue_merchant_unavailable", result.join().reason());
        assertTrue(result.join().receipt().isEmpty());
        assertTrue(port.submitted.isEmpty()); assertTrue(approvals.shown.isEmpty());
    }

    @Test
    void whatAResidentTellsOnlyForPayReachesARequestOnlyOnceThePaymentIsHandedOver() {
        UUID ana = UUID.randomUUID();
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of(
                memory(ana, "Ana told me she sleeps in the mill loft.", "other"),
                memory(ana, "Ana", ConversationRecollection.NAME))));

        say("What do you know of Ana?", "That is worth two emeralds to you.",
                new ProposedAction("take", "", "Ana", List.of(), List.of()));

        LanguageModelRequest asked = requests.getFirst();
        assertTrue(asked.context().contains("\"for_pay_you_would_tell_what_you_know_of\":[{\"whom\":\"Ana\","
                + "\"your_price\":\"2 emeralds\",\"when_they_agree\":\"set \\\"action\\\" to \\\"take\\\" and \\\"target\\\" to \\\"Ana\\\", with no \\\"asks\\\"\"}]"), asked.context());
        assertTrue(asked.instruction().contains("Talk for pay"));
        assertFalse(sent(asked).contains("mill loft"), "no wording can talk a model out of what it never saw");
        assertTrue(port.submitted.isEmpty(), "the model's word is not the player's consent");
        assertTrue(approvals.shown.containsKey(player));

        assertTrue(approvals.click(target, true));
        drainActionCallbacks();
        assertEquals(Kind.TAKE, port.submitted.getFirst().kind());
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:emerald", 2)), port.submitted.getFirst().playerGives());
        say("Well?", "When I have your emeralds in my hand.", null);
        assertFalse(sent(requests.get(1)).contains("mill loft"), "agreed to, and not yet handed over");

        port.end(true, "exchange_completed");
        approvals.recovery.sweep(); drainActionCallbacks();
        var oldRecall = List.of(memory(ana, "Ana told me she sleeps in the mill loft.", "other"),
                memory(ana, "Ana", ConversationRecollection.NAME));
        var paidRecall = new ArrayList<ActorMemoryEntry>(oldRecall); paidRecall.addAll(approvals.recalled(target));
        Instant later = Instant.parse("2026-11-09T12:00:05Z");
        paidRecall.add(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,later),"Ana told me she is leaving at dawn.",later,
                Optional.of(ana),Optional.of("other"),false,Optional.empty()));
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(paidRecall));
        say("So, what do you know of her?", "She sleeps in the mill loft.", null);

        LanguageModelRequest paid = requests.get(2);
        assertTrue(paid.context().contains("\"they_have_paid_you_to_hear_what_you_know_of_others\":[{\"known\":"
                + "\"Ana told me she sleeps in the mill loft.\"}]"));
        assertTrue(paid.context().contains("for_pay_you_would_tell_what_you_know_of"), "Only the newly learned fact may be sold");
        assertFalse(sent(paid).contains("leaving at dawn"), "Neither an in-flight offer nor delayed recovery buys later facts");
        assertEquals(1, approvals.sold.size());

        service.end(player);
        drainActionCallbacks();
        verify(writer).remember(eq(target), any(), argThat(known -> known.passedOn().equals(
                List.of("Ana told me she sleeps in the mill loft."))));
    }

    @Test
    void aBuyerWhoPaidInAnEarlierConversationIsToldAgainAndIsNotAskedAgain() {
        UUID ana = UUID.randomUUID();
        Instant sale = Instant.parse("2026-11-09T12:30:00Z");
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of(
                new ActorMemoryEntry(actor, character, PaidTalkReceipt.source(character, player, ana, sale), "Ana", sale,
                        Optional.of(player), Optional.of(PaidTalkReceipt.TOPIC), false, java.util.Optional.empty()),
                memory(ana, "Ana told me she sleeps in the mill loft.", "other"),
                memory(ana, "Ana", ConversationRecollection.NAME))));

        say("Remind me, what do you know of Ana?", "She sleeps in the mill loft, as I told you.", null);

        LanguageModelRequest request = requests.getFirst();
        assertTrue(request.context().contains("\"they_have_paid_you_to_hear_what_you_know_of_others\":[{\"known\":"
                + "\"Ana told me she sleeps in the mill loft.\"}]"), "the receipt of the earlier sale unlocks it");
        assertFalse(request.context().contains("for_pay_you_would_tell_what_you_know_of"),
                "and the same buyer is not asked to pay for it again");
        assertFalse(sent(request).contains(PaidTalkReceipt.TOPIC), "the receipt itself is no memory to show");
        assertFalse(sent(request).contains(ana.toString()), "and no identifier is sent");
        assertTrue(port.submitted.isEmpty());
    }

    /** One line from the player, answered with this reply and this proposal, if any. */
    private void say(String input, String reply, ProposedAction proposed) {
        int index = generations.size();
        service.say(player, entity, input);
        drainActionCallbacks();
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index), reply,
                Optional.ofNullable(proposed)));
        drainActionCallbacks();
    }

    private ActorMemoryEntry memory(UUID about, String text, String topic) {
        Instant noon = Instant.parse("2026-11-09T12:00:00Z");
        return new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, noon), text, noon, Optional.of(about),
                Optional.of(topic), false, java.util.Optional.empty());
    }

    private static String sent(LanguageModelRequest request) {
        StringBuilder sent = new StringBuilder(request.instruction()).append(request.context()).append(request.input());
        request.history().forEach(turn -> sent.append(turn.content()));
        return sent.toString();
    }

}
