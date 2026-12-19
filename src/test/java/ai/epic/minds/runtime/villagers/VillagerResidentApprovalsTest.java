package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.villagers.api.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Actual public major6 mapping: canonical terms, original operation, unknown and review dominance. */
final class VillagerResidentApprovalsTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerRequestService service = mock(VillagerRequestService.class);
    private final VillagerResidentActions adapter = new VillagerResidentActions(api, () -> true, () -> true);
    private final UUID actor=UUID.randomUUID(), character=UUID.randomUUID(), player=UUID.randomUUID(), offerId=UUID.randomUUID();
    private final VillagerRequestId request = VillagerRequestId.random();
    private final ResidentActionPort.Ask ask = new ResidentActionPort.Ask(actor,character,player,ResidentActionPort.Kind.TAKE,
            Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack("minecraft:emerald",3)));
    private final Instant expiry=Instant.parse("2026-11-17T23:00:00Z");
    private final ResidentActionPort.ApprovalOffer offer = new ResidentActionPort.ApprovalOffer(offerId,ask,expiry);
    @BeforeEach void owner() { when(api.requests()).thenReturn(service); }

    @Test void ownerPreparedCanonicalTermsAreRequiredWithoutChangingThePrice() {
        when(service.prepareApproval(any())).thenAnswer(call -> ApiResult.success(new VillagerPlayerOffer(offerId,call.getArgument(0),expiry)));
        assertEquals(offer, adapter.prepareApproval(ask).offer().orElseThrow());
        verify(service).prepareApproval(new VillagerResidentRequest(VillagerConversationHolds.HOLDER,new ActorId(actor),character,player,
                new VillagerRequestAction.Take(List.of(new ai.epic.core.api.trade.ExchangeLine(
                        new ai.epic.core.api.inventory.ItemKey("minecraft:emerald"),3))),600));
        doAnswer(call -> {
            VillagerResidentRequest original=call.getArgument(0);
            return ApiResult.success(new VillagerPlayerOffer(offerId,new VillagerResidentRequest(original.holder(),original.actorId(),
                    original.identityId(),UUID.randomUUID(),original.action(),original.maxTicks()),expiry));
        }).when(service).prepareApproval(any());
        assertEquals("approval_terms_changed",adapter.prepareApproval(ask).code());
    }
    @Test void aWrongPlayerCannotInvokeTheOwnerDecisionAndTransportFailureIsUnknown() {
        assertTrue(adapter.decideApproval(offer,UUID.randomUUID(),true).isEmpty()); verifyNoInteractions(service);
        when(service.decideApproval(any(),any(),any(),any())).thenThrow(new IllegalStateException("lost reply"));
        assertTrue(adapter.decideApproval(offer,player,true).isEmpty());
        verify(service).decideApproval(VillagerConversationHolds.HOLDER,offerId,player,VillagerPlayerDecision.AGREE);
        verify(service,never()).submit(any());
    }
    @Test void submittedAndRunningNeverProvePaymentButOriginalCompletedTakeWithExchangeDoes() {
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.RUNNING,player,character,Optional.empty()));
        assertFalse(adapter.approval(offer).orElseThrow().paymentCompleted());
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.COMPLETED,player,character,Optional.empty()));
        assertFalse(adapter.approval(offer).orElseThrow().paymentCompleted());
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.COMPLETED,player,character,Optional.of(new ExchangeRequestId(UUID.randomUUID()))));
        assertTrue(adapter.approval(offer).orElseThrow().paymentCompleted());
    }
    @Test void reviewDominatesCompletedHistoryAndCancelledNeverProvesPaidInformation() {
        result(VillagerPlayerApproval.State.REVIEW_REQUIRED,status(VillagerRequestState.COMPLETED,player,character,Optional.of(new ExchangeRequestId(UUID.randomUUID()))));
        var review=adapter.approval(offer).orElseThrow(); assertFalse(review.paymentCompleted());
        assertEquals(ResidentActionPort.ApprovalState.REVIEW_REQUIRED,review.state());
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.CANCELLED,player,character,Optional.of(new ExchangeRequestId(UUID.randomUUID()))));
        assertFalse(adapter.approval(offer).orElseThrow().paymentCompleted());
    }
    @Test void aForeignPlayerCharacterHolderOrRequestCannotBecomePaymentEvidence() {
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.COMPLETED,UUID.randomUUID(),character,Optional.of(new ExchangeRequestId(UUID.randomUUID()))));
        assertTrue(adapter.approval(offer).isEmpty());
        result(VillagerPlayerApproval.State.SUBMITTED,status(VillagerRequestState.COMPLETED,player,UUID.randomUUID(),Optional.of(new ExchangeRequestId(UUID.randomUUID()))));
        assertTrue(adapter.approval(offer).isEmpty());
        var status=status(VillagerRequestState.COMPLETED,player,character,Optional.of(new ExchangeRequestId(UUID.randomUUID())));
        assertThrows(IllegalArgumentException.class, () -> new VillagerPlayerApproval(offerId,VillagerPlayerApproval.State.SUBMITTED,
                Optional.of(VillagerRequestId.random()),Optional.of(status),"completed"),
                "The real API rejects mismatched original request/status identities before projection");
    }
    @Test void recoveryReadsTheExactOriginalOfferAndDoesNotSubmitOrDecide() {
        when(service.approval(any(),any(),any())).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE,"review","Unknown"));
        assertTrue(adapter.approval(offer).isEmpty());
        verify(service).approval(VillagerConversationHolds.HOLDER,offerId,player);
        verify(service,never()).decideApproval(any(),any(),any(),any()); verify(service,never()).submit(any());
    }
    @Test void onlyTheOriginalFullyMatchedPhysicalPickupCompletesAGiftAndNeverBuysInformation() {
        var pickup = new VillagerGroundPickup(new ai.epic.core.api.inventory.PickupRequestId(UUID.randomUUID()), UUID.randomUUID(),
                UUID.randomUUID(), new ai.epic.core.api.inventory.ItemKey("minecraft:emerald"), 3);
        var id = new VillagerRequestId(offerId);
        var status = new VillagerRequestStatus(id, VillagerConversationHolds.HOLDER, new ActorId(actor), character, player,
                VillagerRequestKind.TAKE, VillagerRequestState.COMPLETED, "ground_gift_received", Optional.empty(),
                100, 700, OptionalLong.of(200), Optional.of(pickup));
        when(service.approval(any(), any(), any())).thenReturn(ApiResult.success(new VillagerPlayerApproval(offerId,
                VillagerPlayerApproval.State.SUBMITTED, Optional.of(id), Optional.of(status), "ground_gift_received")));
        var actual = adapter.approval(offer).orElseThrow();
        assertTrue(actual.groundGiftCompleted());
        assertFalse(actual.paymentCompleted());
        var changed = new ResidentActionPort.Ask(actor, character, player, ask.kind(), Optional.empty(), Optional.empty(),
                List.of(), List.of(new ResidentActionPort.Stack("minecraft:emerald", 2)));
        assertFalse(adapter.approval(new ResidentActionPort.ApprovalOffer(offerId, changed, expiry)).orElseThrow().groundGiftCompleted());
        verify(service, never()).decideApproval(any(), any(), any(), any());
    }

    @Test void freeGiftAndOrdinaryInventoryPaymentUseDifferentOwnerEntryPoints() {
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 6));
        when(service.prepareGiftApproval(any())).thenAnswer(call -> ApiResult.success(new VillagerPlayerOffer(offerId, call.getArgument(0), expiry)));
        when(service.prepareApproval(any())).thenAnswer(call -> ApiResult.success(new VillagerPlayerOffer(offerId, call.getArgument(0), expiry)));
        var ground = adapter.prepareGiftApproval(ask);
        assertEquals(offer, ground.offer().orElseThrow());
        assertTrue(ground.acceptsGroundGift());
        var ordinary = adapter.prepareApproval(ask);
        assertEquals(offer, ordinary.offer().orElseThrow());
        assertFalse(ordinary.acceptsGroundGift());
        verify(service).prepareGiftApproval(any());
        verify(service).prepareApproval(any());
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 5));
        var legacy = adapter.prepareGiftApproval(ask);
        assertEquals(offer, legacy.offer().orElseThrow());
        assertFalse(legacy.acceptsGroundGift());
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 6));
        doReturn(ApiResult.failure(ApiOutcome.UNSUPPORTED, "ground_gift_unavailable", "Physical gifts are unavailable."))
                .when(service).prepareGiftApproval(any());
        var unavailable = adapter.prepareGiftApproval(ask);
        assertTrue(unavailable.offer().isEmpty());
        assertFalse(unavailable.acceptsGroundGift());
    }

    private void result(VillagerPlayerApproval.State state,VillagerRequestStatus status) {
        when(service.approval(any(),any(),any())).thenReturn(ApiResult.success(new VillagerPlayerApproval(offerId,state,Optional.of(request),Optional.of(status),"original")));
    }
    private VillagerRequestStatus status(VillagerRequestState state,UUID buyer,UUID identity,Optional<ExchangeRequestId> exchange) {
        return new VillagerRequestStatus(request,VillagerConversationHolds.HOLDER,new ActorId(actor),identity,buyer,VillagerRequestKind.TAKE,
                state,"original",exchange,100,700,state.terminal()?OptionalLong.of(200):OptionalLong.empty());
    }
}
