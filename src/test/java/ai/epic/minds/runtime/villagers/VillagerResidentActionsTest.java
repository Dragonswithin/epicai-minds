package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Ask;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerPlayerOffer;
import java.time.Instant;
import ai.epic.villagers.api.VillagerPlaceOption;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestOffer;
import ai.epic.villagers.api.VillagerRequestPlace;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerTradeQuote;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Offline checks that {@link VillagerResidentActions} asks Villagers' request service for exactly
 * what a conversation wants, as the conversation's holder, and reads its answers faithfully.
 *
 * <p>Villagers' API is mocked: these checks cover the mapping in both directions, a kind of
 * request this build does not know having no kind here, the consent a take or trade carries, a
 * resident's prices and Villagers' judgement of an exchange as it gives them, and
 * failing closed off the server thread or without Villagers. They do not exercise Villagers'
 * policy or any Core work.
 */
final class VillagerResidentActionsTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerRequestService requests = mock(VillagerRequestService.class);
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final VillagerRequestId accepted = VillagerRequestId.random();
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerResidentActions actions =
            new VillagerResidentActions(api, () -> serverThread, () -> available);

    @BeforeEach
    void villagersAcceptsEverything() {
        when(api.requests()).thenReturn(requests);
        when(requests.submit(any())).thenReturn(ApiResult.accepted(accepted));
        when(requests.prepareApproval(any())).thenAnswer(call -> ApiResult.success(new VillagerPlayerOffer(
                UUID.randomUUID(), call.getArgument(0), Instant.parse("2026-11-17T23:00:00Z"))));
        when(requests.offer(any(), any(), any())).thenReturn(ApiResult.success(offer(Optional.empty())));
    }

    @Test
    void realGiftOwnerChecksOriginalPartiesAndConfirmsOnlyThePhysicalOpenOfThatSession() {
        var holder = VillagerConversationHolds.HOLDER;
        var expectedActor = new ActorId(actor);
        when(requests.giftAvailable(holder, expectedActor, character, player)).thenReturn(ApiResult.success(true));
        var original = new java.util.concurrent.CompletableFuture<ApiResult<UUID>>();
        when(requests.openGift(holder, expectedActor, character, player)).thenReturn(original);
        assertTrue(actions.giftAvailable(actor, character, player));
        assertFalse(actions.giftAvailable(actor, UUID.randomUUID(), player));
        var opening = actions.openGift(actor, character, player).toCompletableFuture();
        assertFalse(opening.isDone());
        UUID sessionId = UUID.randomUUID();
        original.complete(ApiResult.success(sessionId));
        assertEquals(Optional.of(sessionId), opening.join());
        verify(requests).openGift(holder, expectedActor, character, player);
        verify(requests, never()).submit(any());
    }

    @Test
    void queuedOrUnknownGiftResultsAreUnconfirmedAndOffThreadCallsCannotReachTheOwner() {
        var holder = VillagerConversationHolds.HOLDER;
        var expectedActor = new ActorId(actor);
        when(requests.openGift(holder, expectedActor, character, player)).thenReturn(
                java.util.concurrent.CompletableFuture.completedFuture(ApiResult.accepted(UUID.randomUUID())));
        assertTrue(actions.openGift(actor, character, player).toCompletableFuture().isCompletedExceptionally());
        serverThread = false;
        assertFalse(actions.giftAvailable(actor, character, player));
        assertTrue(actions.openGift(actor, character, player).toCompletableFuture().join().isEmpty());
        verify(requests).openGift(holder, expectedActor, character, player);
        verify(requests, never()).giftAvailable(any(), any(), any(), any());
    }

    @Test
    void aCarriedMerchantUsesTheActualOwnerSessionAndExactDisplayedTerms() {
        var recipe = ask(Kind.TRADE, Optional.empty(), Optional.empty(),
                List.of(new Stack("minecraft:bread", 2)), List.of(new Stack("minecraft:emerald", 1)), true);
        var original = new java.util.concurrent.CompletableFuture<ApiResult<UUID>>();
        when(api.apiVersion()).thenReturn(new ai.epic.villagers.api.VillagersApiVersion(6, 3));
        when(requests.openMerchant(any())).thenReturn(original);
        assertTrue(actions.offer(actor, player).orElseThrow().carriedMerchant());
        var opened = actions.openMerchant(recipe).toCompletableFuture();
        var bound = ArgumentCaptor.forClass(VillagerResidentRequest.class);
        verify(requests).openMerchant(bound.capture());
        var request = bound.getValue();
        assertEquals(VillagerConversationHolds.HOLDER, request.holder());
        assertEquals(new ActorId(actor), request.actorId());
        assertEquals(character, request.identityId());
        assertEquals(player, request.playerId());
        assertEquals(new VillagerRequestAction.Trade(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 2)),
                List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1))), request.action());
        assertFalse(opened.isDone());
        UUID session = UUID.randomUUID();
        original.complete(ApiResult.success(session));
        assertEquals(Optional.of(session), opened.join());
        verify(requests, never()).prepareApproval(any());
        verify(requests, never()).submit(any());
    }

    @Test
    void storeMerchantPreservesTheOwnersStockSourceIdentityAndBothPaymentLines() {
        when(api.apiVersion()).thenReturn(new ai.epic.villagers.api.VillagersApiVersion(6, 4));
        var session = UUID.randomUUID();
        when(requests.openMerchant(any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(ApiResult.success(session)));
        var bread = List.of(new Stack("minecraft:bread", 8));
        var bill = List.of(new Stack("minecraft:emerald", 1), new Stack("minecraft:apple", 4));
        assertTrue(actions.offer(actor, player).orElseThrow().storeMerchant());
        var ask = ask(Kind.SELL_FROM_STORE, Optional.empty(), Optional.empty(), bread, bill, true);
        assertEquals(Optional.of(session), actions.openMerchant(ask).toCompletableFuture().join());
        var bound = ArgumentCaptor.forClass(VillagerResidentRequest.class);
        verify(requests).openMerchant(bound.capture());
        var request = bound.getValue();
        assertEquals(character, request.identityId());
        assertEquals(player, request.playerId());
        assertEquals(new VillagerRequestAction.SellFromStore(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 8)),
                List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1), new ExchangeLine(new ItemKey("minecraft:apple"), 4))), request.action());
        var otherIdentity = new ResidentActionPort.Ask(actor, UUID.randomUUID(), player, Kind.SELL_FROM_STORE,
                Optional.empty(), Optional.empty(), bread, bill);
        assertTrue(actions.openMerchant(otherIdentity).toCompletableFuture().join().isEmpty());
        verify(requests, never()).submit(any());
        verify(requests, never()).prepareApproval(any());
    }

    @Test
    void queuedUnsupportedAndUnavailableStoreOffersCannotConfirmAPhysicalMerchant() {
        var bill = List.of(new Stack("minecraft:emerald", 1));
        var goods = List.of(new Stack("minecraft:bread", 2));
        var trade = ask(Kind.TRADE, Optional.empty(), Optional.empty(), goods, bill, true);
        when(api.apiVersion()).thenReturn(new ai.epic.villagers.api.VillagersApiVersion(6, 2));
        assertFalse(actions.offer(actor, player).orElseThrow().carriedMerchant());
        assertTrue(actions.openMerchant(trade).toCompletableFuture().join().isEmpty());
        when(api.apiVersion()).thenReturn(new ai.epic.villagers.api.VillagersApiVersion(6, 3));
        var current = offer(Optional.empty());
        var unavailable = new EnumMap<>(current.unavailable());
        unavailable.put(VillagerRequestKind.SELL_FROM_STORE, "merchant_unavailable");
        var carriedOnly = new VillagerRequestOffer(current.actorId(), current.identityId(), current.available().stream()
                .filter(kind -> kind != VillagerRequestKind.SELL_FROM_STORE).toList(), unavailable, current.places(), current.running());
        when(requests.offer(any(), any(), any())).thenReturn(ApiResult.success(carriedOnly));
        assertFalse(actions.offer(actor, player).orElseThrow().storeMerchant());
        assertTrue(actions.openMerchant(ask(Kind.SELL_FROM_STORE, Optional.empty(), Optional.empty(),
                goods, bill, true)).toCompletableFuture().join().isEmpty());
        verify(requests, never()).openMerchant(any());
        when(requests.openMerchant(any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(
                ApiResult.accepted(UUID.randomUUID())));
        assertTrue(actions.openMerchant(trade).toCompletableFuture().isCompletedExceptionally());
        verify(requests).openMerchant(any());
    }

    @Test
    void anOfferKeepsKindsCodesPlaceLabelsAndWhoseRequestIsRunning() {
        VillagerRequestStatus running = status(VillagerRequestState.RUNNING, "following", new PluginKey("someone-else"));
        when(requests.offer(any(), any(), any())).thenReturn(ApiResult.success(offer(Optional.of(running))));

        ResidentActionPort.Offer offer = actions.offer(actor, player).orElseThrow();

        verify(requests).offer(VillagerConversationHolds.HOLDER, new ActorId(actor), player);
        assertTrue(offer.available().contains(Kind.FOLLOW) && offer.available().contains(Kind.GO_TO));
        assertEquals("kind_disabled", offer.unavailable().get(Kind.FIGHT));
        assertEquals(List.of("home"), offer.places());
        assertEquals(new ResidentActionPort.Running(running.requestId().value(), Kind.FOLLOW, false),
                offer.running().orElseThrow());

        when(requests.offer(any(), any(), any()))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "No resident."));
        assertTrue(actions.offer(actor, player).isEmpty());
    }

    @Test
    void aVillagersKindThisBuildDoesNotKnowIsNoKindOfItsOwn() {
        assertEquals(Optional.of(Kind.GO_TO), VillagerResidentActions.kind("GO_TO"));
        assertEquals(Optional.empty(), VillagerResidentActions.kind("A_KIND_ADDED_LATER"),
                "left out of an offer, so the kinds this build knows stay on it");
    }

    @Test
    void eachKindIsSubmittedAsItsVillagersActionForABoundedTime() {
        assertTrue(actions.submit(ask(Kind.FOLLOW, Optional.empty(), Optional.empty(), List.of(), List.of(), false)).accepted());
        VillagerResidentRequest follow = submitted(1);
        assertEquals(VillagerConversationHolds.HOLDER, follow.holder());
        assertEquals(new ActorId(actor), follow.actorId());
        assertEquals(character, follow.identityId());
        assertEquals(player, follow.playerId());
        assertEquals(new VillagerRequestAction.Follow(), follow.action());
        assertEquals(6_000, follow.maxTicks());

        actions.submit(ask(Kind.GO_TO, Optional.of("home"), Optional.empty(), List.of(), List.of(), false));
        assertEquals(new VillagerRequestAction.GoTo(new VillagerRequestPlace.Home()), submitted(2).action());
        assertEquals(6_000, submitted(2).maxTicks(), "a walk across a village can take minutes");
        actions.submit(ask(Kind.LEAD, Optional.of("home"), Optional.empty(), List.of(), List.of(), false));
        assertEquals(new VillagerRequestAction.Lead(new VillagerRequestPlace.Home()), submitted(3).action(),
                "showing the way names an offered place as a walk does");

        UUID zombie = UUID.randomUUID();
        actions.submit(ask(Kind.FIGHT, Optional.empty(), Optional.of(zombie), List.of(), List.of(), false));
        assertEquals(new VillagerRequestAction.Fight(zombie), submitted(4).action());

        actions.submit(ask(Kind.GIVE, Optional.empty(), Optional.empty(), List.of(new Stack("minecraft:bread", 2)), List.of(), true));
        assertEquals(new VillagerRequestAction.Give(List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 2))),
                submitted(5).action());
    }

    @Test
    void directCostsAndGoodsApprovalAreRefusedWithoutCallingTheOwner() {
        var take = ask(Kind.TAKE, Optional.empty(), Optional.empty(), List.of(), List.of(new Stack("minecraft:emerald", 1)), false);
        assertEquals("approval_required", actions.submit(take).code());
        var goods = ask(Kind.TRADE, Optional.empty(), Optional.empty(), List.of(new Stack("minecraft:bread", 1)), take.playerGives(), true);
        assertTrue(actions.prepareApproval(goods).offer().isEmpty());
        verify(requests, never()).submit(any());
        verify(requests, never()).prepareApproval(any());
    }

    @Test
    void aSaleFromTheStoreIsAskedForWithConsentAndItsPricesAndJudgementAreTheStores() {
        List<Stack> bread = List.of(new Stack("minecraft:bread", 8));
        List<Stack> emerald = List.of(new Stack("minecraft:emerald", 1));
        assertTrue(actions.prepareApproval(ask(Kind.SELL_FROM_STORE, Optional.empty(), Optional.empty(), bread, emerald, true)).offer().isEmpty());

        ItemKey currency = new ItemKey("minecraft:emerald");
        VillagerPriceList list = mock(VillagerPriceList.class);
        when(list.currency()).thenReturn(currency);
        when(list.currencyCarried()).thenReturn(5);
        when(list.sells()).thenReturn(List.of(new VillagerPriceTerms(new ItemKey("minecraft:bread"), 4, 1, 20)));
        when(list.buys()).thenReturn(List.of());
        when(requests.storePrices(any(), any(), any(), any())).thenReturn(ApiResult.success(list));
        assertEquals(new ResidentActionPort.Prices("minecraft:emerald", 5,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 4, 1, 20)), List.of()),
                actions.storePrices(actor, player).orElseThrow());
        verify(requests).storePrices(VillagerConversationHolds.HOLDER, new ActorId(actor), player, currency);

        VillagerTradeQuote shortOf = mock(VillagerTradeQuote.class);
        when(shortOf.acceptable()).thenReturn(false);
        when(shortOf.refusal()).thenReturn(Optional.of("store_short"));
        when(requests.storeQuote(any(), any(), any(), any(), any())).thenReturn(ApiResult.success(shortOf));
        ResidentActionPort.Quote judged = actions.storeQuote(actor, player, bread, emerald).orElseThrow();
        assertEquals("store_short", judged.refusal());
        assertTrue(judged.playerGivesInstead().isEmpty(), "counters come only with a price too low");
        assertTrue(actions.storeQuote(actor, player, List.of(), emerald).isEmpty(), "a sale names goods");
    }

    @Test
    void anOrderIsAskedForAsOneMadeLineWithConsentAndTheCraftersOfferIsProjected() {
        List<Stack> bucket = List.of(new Stack("minecraft:bucket", 1));
        List<Stack> paid = List.of(new Stack("minecraft:emerald", 2), new Stack("minecraft:iron_ingot", 1));
        actions.prepareApproval(ask(Kind.CRAFT_TO_ORDER, Optional.empty(), Optional.empty(), bucket, paid, true));
        VillagerResidentRequest order = prepared(1);
        List<ExchangeLine> playerGives = List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 2),
                new ExchangeLine(new ItemKey("minecraft:iron_ingot"), 1));
        assertEquals(new VillagerRequestAction.CraftToOrder(new ExchangeLine(new ItemKey("minecraft:bucket"), 1),
                playerGives), order.action());

        when(requests.craftOffer(any(), any(), any(), any())).thenReturn(ApiResult.success(
                new ai.epic.villagers.api.VillagerCraftOffer(new ActorId(actor), UUID.randomUUID(),
                        new ItemKey("minecraft:emerald"), List.of(new ai.epic.villagers.api.VillagerCraftTerms(
                        new ItemKey("minecraft:bucket"), 1, 2, 3,
                        List.of(new ExchangeLine(new ItemKey("minecraft:iron_ingot"), 3)), 2400)), Optional.empty())));
        assertEquals(new ResidentActionPort.CraftOffer("minecraft:emerald", List.of(new ResidentActionPort.CraftTerms(
                "minecraft:bucket", 1, 2, 3, List.of(new Stack("minecraft:iron_ingot", 3)), 2400)), Optional.empty()),
                actions.craftOffer(actor, player).orElseThrow());
    }

    @Test
    void aHireIsAskedForItsMinutesWithItsPayApartFromWhatAPorterCarries() {
        List<Stack> given = List.of(new Stack("minecraft:emerald", 2), new Stack("minecraft:cobblestone", 32));
        actions.prepareApproval(new ResidentActionPort.Ask(actor, character, player, Kind.HIRE, Optional.of("porter"),
                Optional.empty(), List.of(), given, 10));
        VillagerResidentRequest hire = prepared(1);
        assertEquals(new VillagerRequestAction.Hire(ai.epic.villagers.api.VillagerHireWork.PORTER,
                List.of(new ExchangeLine(new ItemKey("minecraft:cobblestone"), 32)),
                List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 2))), hire.action());
        assertEquals(10 * ai.epic.villagers.api.VillagerRequestService.HIRE_MINUTE_TICKS, hire.maxTicks());

        when(requests.hireOffer(any(), any(), any(), any())).thenReturn(ApiResult.success(
                new ai.epic.villagers.api.VillagerHireOffer(new ActorId(actor), UUID.randomUUID(),
                        new ItemKey("minecraft:emerald"), List.of(new ai.epic.villagers.api.VillagerHireTerms(
                        ai.epic.villagers.api.VillagerHireWork.GUARD, 5, 1)),
                        Map.of(ai.epic.villagers.api.VillagerHireWork.PORTER, "on_duty"),
                        20 * ai.epic.villagers.api.VillagerRequestService.HIRE_MINUTE_TICKS)));
        assertEquals(new ResidentActionPort.HireOffer("minecraft:emerald",
                List.of(new ResidentActionPort.HireTerms("guard", 5, 1)), Map.of("porter", "on_duty"), 20),
                actions.hireOffer(actor, player).orElseThrow());
    }

    @Test
    void aPlantingIsAskedForItsOneItemWithWhatThePlayerGivesAndJudgedFirst() {
        List<Stack> own = List.of(new Stack("minecraft:oak_sapling", 1));
        actions.prepareApproval(ask(Kind.PLANT, Optional.empty(), Optional.empty(), own, own, true));
        VillagerResidentRequest plant = prepared(1);
        assertEquals(new VillagerRequestAction.Plant(new ItemKey("minecraft:oak_sapling"),
                List.of(new ExchangeLine(new ItemKey("minecraft:oak_sapling"), 1))), plant.action());
        assertEquals(6_000, plant.maxTicks());

        VillagerTradeQuote fine = mock(VillagerTradeQuote.class);
        when(fine.acceptable()).thenReturn(true);
        when(fine.refusal()).thenReturn(Optional.empty());
        when(requests.plantQuote(any(), any(), any(), any(), any())).thenReturn(ApiResult.success(fine));
        assertTrue(actions.plantQuote(actor, player, "minecraft:oak_sapling", own).orElseThrow().acceptable());
        verify(requests).plantQuote(VillagerConversationHolds.HOLDER, new ActorId(actor), player,
                new ItemKey("minecraft:oak_sapling"), List.of(new ExchangeLine(new ItemKey("minecraft:oak_sapling"), 1)));
    }

    @Test
    void aPlacingIsAskedForThePlayersOneLineOfBlocksAndJudgedFirst() {
        List<Stack> blocks = List.of(new Stack("minecraft:cobblestone", 4));
        actions.prepareApproval(ask(Kind.PLACE_BLOCKS, Optional.empty(), Optional.empty(), List.of(), blocks, true));
        VillagerResidentRequest place = prepared(1);
        assertEquals(new VillagerRequestAction.Place(new ExchangeLine(new ItemKey("minecraft:cobblestone"), 4)),
                place.action());
        assertEquals(6_000, place.maxTicks());
        assertEquals(Optional.of(Kind.PLACE_BLOCKS), VillagerResidentActions.kind("PLACE"));

        VillagerTradeQuote refused = mock(VillagerTradeQuote.class);
        when(refused.acceptable()).thenReturn(false);
        when(refused.refusal()).thenReturn(Optional.of("place_kept_clear"));
        when(requests.placeQuote(any(), any(), any(), any())).thenReturn(ApiResult.success(refused));
        assertEquals("place_kept_clear", actions.placeQuote(actor, player, blocks.getFirst()).orElseThrow().refusal());
        verify(requests).placeQuote(VillagerConversationHolds.HOLDER, new ActorId(actor), player,
                new ExchangeLine(new ItemKey("minecraft:cobblestone"), 4));
    }

    @Test
    void aRefusalOrAnUnknownPlaceOrTargetIsAnsweredWithItsCode() {
        when(requests.submit(any())).thenReturn(ApiResult.failure(ApiOutcome.CONFLICT, "asleep", "Asleep."));
        ResidentActionPort.Answer refused =
                actions.submit(ask(Kind.STAY, Optional.empty(), Optional.empty(), List.of(), List.of(), false));
        assertFalse(refused.accepted());
        assertEquals("asleep", refused.code());

        assertEquals("place_unknown", actions.submit(
                ask(Kind.GO_TO, Optional.of("the moon"), Optional.empty(), List.of(), List.of(), false)).code());
        assertEquals("target_not_visible", actions.submit(
                ask(Kind.FIGHT, Optional.empty(), Optional.empty(), List.of(), List.of(), false)).code());
        verify(requests).submit(any());
    }

    @Test
    void progressSeparatesLiveEndedAndFailed() {
        when(requests.status(accepted)).thenReturn(
                ApiResult.success(status(VillagerRequestState.RUNNING, "walking", VillagerConversationHolds.HOLDER)));
        assertEquals(new ResidentActionPort.Progress(false, true, "walking"), actions.progress(accepted.value()).orElseThrow());

        when(requests.status(accepted)).thenReturn(
                ApiResult.success(status(VillagerRequestState.EXPIRED, "expired", VillagerConversationHolds.HOLDER)));
        assertEquals(new ResidentActionPort.Progress(true, true, "expired"), actions.progress(accepted.value()).orElseThrow());

        when(requests.status(accepted)).thenReturn(ApiResult.success(new VillagerRequestStatus(accepted,
                VillagerConversationHolds.HOLDER, new ActorId(actor), character, player, VillagerRequestKind.GO_TO,
                VillagerRequestState.EXPIRED, "expired", Optional.empty(), 100, 6_100, OptionalLong.of(6_100))));
        assertEquals(new ResidentActionPort.Progress(true, false, "expired"), actions.progress(accepted.value()).orElseThrow(),
                "a walk that ran out of time did not arrive");

        when(requests.status(accepted)).thenReturn(
                ApiResult.success(status(VillagerRequestState.FAILED, "player_lost", VillagerConversationHolds.HOLDER)));
        assertEquals(new ResidentActionPort.Progress(true, false, "player_lost"), actions.progress(accepted.value()).orElseThrow());

        when(requests.status(accepted))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "request_not_found", "Forgotten."));
        assertTrue(actions.progress(accepted.value()).isEmpty());

        actions.cancel(accepted.value());
        verify(requests).cancel(VillagerConversationHolds.HOLDER, accepted);
    }

    @Test
    void pricesAndAJudgementAreReadAsVillagersGivesThemAndAnOlderVillagersHasNone() {
        ItemKey emerald = new ItemKey("minecraft:emerald");
        VillagerPriceList list = mock(VillagerPriceList.class);
        when(list.currency()).thenReturn(emerald);
        when(list.currencyCarried()).thenReturn(3);
        when(list.sells()).thenReturn(List.of(new VillagerPriceTerms(new ItemKey("minecraft:bread"), 3, 1, 12)));
        when(list.buys()).thenReturn(List.of(new VillagerPriceTerms(new ItemKey("minecraft:oak_log"), 8, 1, 2)));
        when(requests.prices(any(), any(), any(), any())).thenReturn(ApiResult.success(list));

        assertEquals(new ResidentActionPort.Prices("minecraft:emerald", 3,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 3, 1, 12)),
                List.of(new ResidentActionPort.Terms("minecraft:oak_log", 8, 1, 2))),
                actions.prices(actor, player).orElseThrow());
        verify(requests).prices(VillagerConversationHolds.HOLDER, new ActorId(actor), player, emerald);

        VillagerTradeQuote tooLow = mock(VillagerTradeQuote.class);
        when(tooLow.acceptable()).thenReturn(false);
        when(tooLow.refusal()).thenReturn(Optional.of("price_too_low"));
        when(tooLow.counterPlayerGives()).thenReturn(Optional.of(List.of(new ExchangeLine(emerald, 2))));
        when(tooLow.counterResidentGives()).thenReturn(Optional.empty());
        when(requests.quote(any(), any(), any(), any(), any())).thenReturn(ApiResult.success(tooLow));
        List<Stack> bread = List.of(new Stack("minecraft:bread", 4));
        List<Stack> one = List.of(new Stack("minecraft:emerald", 1));

        assertEquals(new ResidentActionPort.Quote(false, "price_too_low", List.of(new Stack("minecraft:emerald", 2)),
                List.of()), actions.quote(actor, player, bread, one).orElseThrow());
        verify(requests).quote(VillagerConversationHolds.HOLDER, new ActorId(actor), player,
                List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 4)), List.of(new ExchangeLine(emerald, 1)));

        VillagerTradeQuote needed = mock(VillagerTradeQuote.class);
        when(needed.acceptable()).thenReturn(false);
        when(needed.refusal()).thenReturn(Optional.of("item_needed"));
        when(needed.counterPlayerGives()).thenReturn(Optional.of(List.of(new ExchangeLine(emerald, 9))));
        when(requests.quote(any(), any(), any(), any(), any())).thenReturn(ApiResult.success(needed));
        assertEquals(new ResidentActionPort.Quote(false, "item_needed", List.of(), List.of()),
                actions.quote(actor, player, bread, one).orElseThrow(), "a counter is only for a price that was too low");

        VillagerTradeQuote fair = mock(VillagerTradeQuote.class);
        when(fair.acceptable()).thenReturn(true);
        when(requests.quote(any(), any(), any(), any(), any())).thenReturn(ApiResult.success(fair));
        assertEquals(new ResidentActionPort.Quote(true, "", List.of(), List.of()),
                actions.quote(actor, player, bread, one).orElseThrow());

        assertTrue(actions.quote(actor, player, List.of(), List.of()).isEmpty(), "nothing to judge");
        when(requests.prices(any(), any(), any(), any()))
                .thenReturn(ApiResult.failure(ApiOutcome.INVALID, "currency_unpriced", "No price."));
        assertTrue(actions.prices(actor, player).isEmpty());
        when(requests.prices(any(), any(), any(), any())).thenThrow(new IllegalStateException("prices"));
        when(requests.quote(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("quote"));
        assertTrue(actions.prices(actor, player).isEmpty(), "a read that fails is no price list");
        assertTrue(actions.quote(actor, player, bread, one).isEmpty());
    }

    @Test
    void offTheServerThreadOrWithoutVillagersNothingIsAsked() {
        serverThread = false;
        assertTrue(actions.offer(actor, player).isEmpty());
        serverThread = true;
        available = false;
        assertEquals("villagers_unavailable", actions.submit(
                ask(Kind.FOLLOW, Optional.empty(), Optional.empty(), List.of(), List.of(), false)).code());
        assertTrue(actions.progress(accepted.value()).isEmpty());
        actions.cancel(accepted.value());
        verifyNoInteractions(requests);
        verify(api, never()).requests();
    }

    private Ask ask(Kind kind, Optional<String> place, Optional<UUID> target, List<Stack> residentGives,
                    List<Stack> playerGives, boolean consents) {
        return new Ask(actor, character, player, kind, place, target, residentGives, playerGives);
    }

    private VillagerResidentRequest prepared(int times) {
        ArgumentCaptor<VillagerResidentRequest> captor = ArgumentCaptor.forClass(VillagerResidentRequest.class);
        verify(requests, org.mockito.Mockito.times(times)).prepareApproval(captor.capture());
        return captor.getValue();
    }

    private VillagerResidentRequest submitted(int times) {
        ArgumentCaptor<VillagerResidentRequest> captor = ArgumentCaptor.forClass(VillagerResidentRequest.class);
        verify(requests, org.mockito.Mockito.times(times)).submit(captor.capture());
        return captor.getValue();
    }

    private VillagerRequestOffer offer(Optional<VillagerRequestStatus> running) {
        Map<VillagerRequestKind, String> unavailable = new EnumMap<>(VillagerRequestKind.class);
        unavailable.put(VillagerRequestKind.FIGHT, "kind_disabled");
        List<VillagerRequestKind> available = java.util.Arrays.stream(VillagerRequestKind.values())
                .filter(kind -> kind != VillagerRequestKind.FIGHT).toList();
        return new VillagerRequestOffer(new ActorId(actor), character, available, unavailable,
                List.of(new VillagerPlaceOption(new VillagerRequestPlace.Home(), "home")), running);
    }

    private VillagerRequestStatus status(VillagerRequestState state, String code, PluginKey holder) {
        return new VillagerRequestStatus(accepted, holder, new ActorId(actor), character, player,
                VillagerRequestKind.FOLLOW, state, code, Optional.empty(), 100, 6_100,
                state.terminal() ? OptionalLong.of(200) : OptionalLong.empty());
    }
}
