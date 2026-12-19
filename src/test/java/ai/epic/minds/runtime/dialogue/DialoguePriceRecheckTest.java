package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import ai.epic.minds.runtime.dialogue.DialoguePriceFreshnessTest.Fixture;
import static ai.epic.minds.runtime.dialogue.DialoguePriceFreshnessTest.prices;

/**
 * Changes owner identity, stock or price evidence between prompt and reply.
 * The deferred fixture controls publication without a live provider.
 */
final class DialoguePriceRecheckTest {
    @Test
    void unrelatedGreetingWeatherAndUnpricedPurseTalkSurviveChangedOwnerStock() {
        for (String reply : List.of("Good morning.", "It looks like rain today.", "I have two emeralds saved.")) {
            Fixture fixture = new Fixture();
            CompletableFuture<DialogueTurnResult> turn = fixture.ask();
            fixture.prices.put(fixture.player, Optional.of(prices(13, 3)));
            fixture.reply(reply);
            assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
            assertEquals(List.of(reply), fixture.sent);
            assertEquals(1, fixture.requests.size());
        }
    }

    @Test
    void unrelatedGreetingStillPublishesIfTheOwnerBecomesUnavailable() {
        Fixture fixture = new Fixture();
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.ownerPresent = false;
        fixture.reply("Good morning.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("Good morning."), fixture.sent);
        verify(fixture.owner, times(1)).storePrices(fixture.actor, fixture.player);
    }

    @Test
    void paidTalkOnlyKeepsMindsPriceWithoutDependingOnUnrelatedOwnerTerms() {
        Fixture fixture = new Fixture(List.of(new PaidTalk.Offer(UUID.randomUUID(), "Garrick", 1, 3, java.time.Instant.EPOCH)));
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.prices.put(fixture.player, Optional.of(prices(13, 9)));
        fixture.reply("For one emerald I will tell you of Garrick.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("For three emeralds I will tell you of Garrick."), fixture.sent);
        verify(fixture.owner, times(1)).storePrices(fixture.actor, fixture.player);
        assertEquals(1, fixture.requests.size());
    }

    @Test
    void disabledOrAbsentOwnerStillPermitsOrdinaryDialogue() {
        Fixture fixture = new Fixture();
        fixture.ownerPresent = false;
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.reply("It looks like rain today.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("It looks like rain today."), fixture.sent);
        verify(fixture.owner, never()).offer(any(), any());
    }

    @Test
    void aMerchantMustBeAvailableAtTheOfferAndAtPublicationEvenIfEveryPriceRemainsUnchanged() {
        for (boolean initiallyOpenable : List.of(true, false)) {
            Fixture fixture = new Fixture();
            var kinds = Set.of(ResidentActionPort.Kind.TRADE);
            var before = new ResidentActionPort.Offer(kinds, Map.of(), List.of(), Optional.empty(), initiallyOpenable);
            var after = new ResidentActionPort.Offer(kinds, Map.of(), List.of(), Optional.empty(), !initiallyOpenable);
            when(fixture.owner.offer(fixture.actor, fixture.player)).thenReturn(Optional.of(before));
            when(fixture.owner.prices(fixture.actor, fixture.player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                    "minecraft:emerald", 4, List.of(new ResidentActionPort.Terms("minecraft:bread", 2, 1, 8)), List.of())));
            var turn = fixture.ask();
            when(fixture.owner.offer(fixture.actor, fixture.player)).thenReturn(Optional.of(after));
            fixture.reply("Here is my offer.", Optional.of(new ProposedAction("trade", "", "",
                    List.of(new ProposedAction.Item("bread", 2)), List.of(new ProposedAction.Item("emerald", 1)))));
            assertEquals("dialogue_merchant_unavailable", turn.join().reason());
            assertTrue(fixture.sent.isEmpty());
            verify(fixture.owner, never()).openMerchant(any());
            verify(fixture.owner, never()).prepareApproval(any());
        }
    }

    @Test
    void storePriceReplyDoesNotDependOnUnrelatedOwnTradePrices() {
        Fixture fixture = new Fixture();
        when(fixture.owner.offer(fixture.actor, fixture.player)).thenReturn(Optional.of(new ResidentActionPort.Offer(
                Set.of(ResidentActionPort.Kind.SELL_FROM_STORE, ResidentActionPort.Kind.TRADE),
                Map.of(), List.of(), Optional.empty())));
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        when(fixture.owner.prices(fixture.actor, fixture.player)).thenReturn(Optional.of(new ResidentActionPort.Prices(
                "minecraft:emerald", 0, List.of(new ResidentActionPort.Terms("minecraft:white_wool", 1, 8, 2)), List.of())));
        fixture.reply("The store has 26 wheat seeds for one emerald.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("The village can spare 26 wheat seeds for one emerald."), fixture.sent);
    }

    @Test
    void monetaryProposalStillRequiresFreshTermsEvenWithoutSpokenMoney() {
        Fixture fixture = new Fixture();
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.prices.put(fixture.player, Optional.of(prices(13, 3)));
        fixture.reply("Certainly.", Optional.of(new ProposedAction("sell_from_store", "", "",
                List.of(new ProposedAction.Item("wheat seeds", 26)), List.of(new ProposedAction.Item("emerald", 1)))));
        assertEquals("dialogue_prices_changed", turn.join().reason());
        assertTrue(fixture.sent.isEmpty());
        verify(fixture.owner, never()).submit(any());
    }

    @Test
    void latePlayerStandingPriceCannotPublishTheEarlierCheaperPriceOnlyReply() {
        Fixture fixture = new Fixture();
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.prices.put(fixture.player, Optional.of(prices(26, 3)));
        fixture.reply("The store has 26 wheat seeds for one emerald.");
        assertEquals("dialogue_prices_changed", turn.join().reason());
        assertTrue(fixture.sent.isEmpty());
    }

    @Test
    void lateWholeUnitCannotPublishTheEarlierLotsPriceOnlyReply() {
        Fixture fixture = new Fixture();
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.prices.put(fixture.player, Optional.of(prices(13, 1)));
        fixture.reply("The store has 26 wheat seeds for one emerald.");
        assertEquals("dialogue_prices_changed", turn.join().reason());
        assertTrue(fixture.sent.isEmpty());
    }

    @Test
    void unchangedAuthorityStillCorrectsTheWordsAndUsesOnlyCapturedListeners() {
        Fixture fixture = new Fixture();
        UUID heard = UUID.randomUUID();
        fixture.listeners = List.of(heard);
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.listeners = List.of(UUID.randomUUID());
        fixture.reply("The store has 26 wheat seeds for two emeralds.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("The village can spare 26 wheat seeds for one emerald."), fixture.sent);
        assertEquals(List.of(heard), fixture.publishedListeners);
        assertEquals(fixture.sent.getFirst(), turn.join().receipt().orElseThrow().residentText());
        assertEquals(1, fixture.requests.size(), "no second generation or replacement dialogue");
    }

    @Test
    void changedCurrencyOrMissingListingCannotMakeTheEarlierCurrencyUnchecked() {
        for (Optional<ResidentActionPort.Prices> current : List.of(Optional.of(
                new ResidentActionPort.Prices("minecraft:diamond", 0,
                        prices(26, 1).sells(), List.of())), Optional.<ResidentActionPort.Prices>empty())) {
            Fixture fixture = new Fixture();
            CompletableFuture<DialogueTurnResult> turn = fixture.ask();
            fixture.prices.put(fixture.player, current);
            fixture.reply("The store has 26 wheat seeds for one emerald.");
            assertEquals("dialogue_prices_changed", turn.join().reason());
            assertTrue(fixture.sent.isEmpty());
        }
    }

    @Test
    void anUnavailableWorldPriceReadOrLostOwnerCannotReusePromptTerms() {
        for (boolean lostOwner : List.of(false, true)) {
            Fixture fixture = new Fixture();
            CompletableFuture<DialogueTurnResult> turn = fixture.ask();
            if (lostOwner) {
                fixture.ownerPresent = false;
            } else {
                when(fixture.owner.storePrices(fixture.actor, fixture.player))
                        .thenThrow(new IllegalStateException("private unavailable world evidence"));
            }
            fixture.reply("The store has 26 wheat seeds for one emerald.");
            assertEquals("dialogue_prices_changed", turn.join().reason());
            assertTrue(fixture.sent.isEmpty());
            assertEquals(1, fixture.requests.size());
        }
    }

    @Test
    void currentTermsAreReadForThisPlayerOnlyAndAnotherPlayersStandingIsNotAuthority() {
        Fixture fixture = new Fixture();
        UUID otherPlayer = UUID.randomUUID();
        fixture.prices.put(otherPlayer, Optional.of(prices(26, 7)));
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.reply("The store has 26 wheat seeds for one emerald.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        verify(fixture.owner, times(2)).storePrices(fixture.actor, fixture.player);
        verify(fixture.owner, never()).storePrices(fixture.actor, otherPlayer);
        assertEquals(fixture.player, turn.join().receipt().orElseThrow().playerId());
    }

    @Test
    void replacementIdentityStopsBeforeAnyFreshPriceRead() {
        Fixture fixture = new Fixture();
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        when(fixture.minds.captureResident(any())).thenReturn(ApiResult.success(new VillagerMindContext(
                fixture.actor, UUID.randomUUID(), "Pearl", "farmer", "female", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed")));
        fixture.reply("The store has 26 wheat seeds for one emerald.");
        assertEquals("dialogue_resident_changed", turn.join().reason());
        assertTrue(fixture.sent.isEmpty());
        verify(fixture.owner, times(1)).storePrices(fixture.actor, fixture.player);
    }

    @Test
    void unchangedPricesDoNotBypassLostPermissionOrReplacedBodyOrUnavailableCapture() {
        for (int change = 0; change < 3; change++) {
            Fixture fixture = new Fixture();
            CompletableFuture<DialogueTurnResult> turn = fixture.ask();
            switch (change) {
                case 0 -> fixture.permitted = false;
                case 1 -> fixture.currentTarget = new DialogueTarget(fixture.actor, fixture.character,
                        UUID.randomUUID(), fixture.player, "Interface", "Pearl");
                default -> fixture.available = false;
            }
            fixture.reply("The store has 26 wheat seeds for one emerald.");
            assertEquals("dialogue_publication_rejected", turn.join().reason());
            assertTrue(fixture.sent.isEmpty());
        }
    }

    @Test
    void unpricedConversationStillTalksWhenAnUnpricedOwnerDisappears() {
        Fixture fixture = new Fixture();
        fixture.prices.put(fixture.player, Optional.empty());
        CompletableFuture<DialogueTurnResult> turn = fixture.ask();
        fixture.ownerPresent = false;
        fixture.reply("Good morning.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("Good morning."), fixture.sent);
    }

}
