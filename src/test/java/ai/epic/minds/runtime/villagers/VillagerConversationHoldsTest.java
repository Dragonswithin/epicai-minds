package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Status;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementLeaving;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementService;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that Villagers' engagement outcomes map onto Minds' hold statuses and that nothing
 * reaches the mocked provider off the server thread or after it is lost. Tests this consumer's
 * use of the public contract, not the Villagers implementation.
 */
final class VillagerConversationHoldsTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerEngagementService engagements = mock(VillagerEngagementService.class);
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicBoolean available = new AtomicBoolean(true);
    private final UUID actor = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final VillagerEngagementId id = VillagerEngagementId.random();
    private final VillagerConversationHolds holds = new VillagerConversationHolds(api, main::get, available::get);

    @BeforeEach
    void provider() {
        when(api.engagements()).thenReturn(engagements);
    }

    @Test
    void requestFacesThePlayerUnderMindsHolderAndReason() {
        when(engagements.engage(any())).thenReturn(ApiResult.accepted(id));

        ResidentHoldPort.Result result = holds.hold(actor, player, 1_200);

        assertEquals(Status.HELD, result.status());
        assertEquals(Optional.of(id.value()), result.holdId());
        verify(engagements).engage(new VillagerEngagementRequest(VillagerConversationHolds.HOLDER, new ActorId(actor),
                VillagerConversationHolds.REASON, 1_200, Optional.of(player)));
    }

    @Test
    void renewalReturnsTheSameHoldAsHeld() {
        when(engagements.engage(any())).thenReturn(ApiResult.success(id));

        assertEquals(Optional.of(id.value()), holds.hold(actor, player, 1_200).holdId());
    }

    @Test
    void refusalsMapToExplicitStatusesWithTheirCode() {
        assertRefused(ApiOutcome.CONFLICT, "resident_engaged", Status.CONFLICT);
        assertRefused(ApiOutcome.CONFLICT, "resident_busy", Status.BUSY);
        assertRefused(ApiOutcome.NOT_FOUND, "resident_not_observed", Status.NOT_FOUND);
        assertRefused(ApiOutcome.UNAVAILABLE, "server_thread_required", Status.UNAVAILABLE);
        assertRefused(ApiOutcome.INVALID, "request_required", Status.UNAVAILABLE);
    }

    @Test
    void offThreadOrLostProviderIsNeverCalled() {
        main.set(false);
        assertEquals("server_thread_required", holds.hold(actor, player, 1_200).code());
        assertFalse(holds.release(id.value()));
        main.set(true);
        available.set(false);
        assertEquals("villagers_unavailable", holds.hold(actor, player, 1_200).code());
        assertFalse(holds.release(id.value()));

        verifyNoInteractions(api, engagements);
    }

    @Test
    void providerExceptionOrInvalidDurationIsUnavailable() {
        assertEquals("villagers_hold_failed", holds.hold(actor, player, 6_001).code());
        when(engagements.engage(any())).thenThrow(new NoClassDefFoundError("private provider type"));
        assertEquals(Status.UNAVAILABLE, holds.hold(actor, player, 1_200).status());
    }

    @Test
    void releaseTreatsAlreadyEndedAsDoneAndOtherFailuresAsNot() {
        VillagerEngagementStatus ended = new VillagerEngagementStatus(id, new ActorId(actor),
                VillagerConversationHolds.HOLDER, VillagerConversationHolds.REASON, Optional.of(player),
                VillagerEngagementState.RELEASED, 1, 2, Optional.empty(), Optional.empty());
        when(engagements.release(VillagerConversationHolds.HOLDER, id)).thenReturn(ApiResult.success(ended));
        assertTrue(holds.release(id.value()));
        when(engagements.release(VillagerConversationHolds.HOLDER, id))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "engagement_unknown", "Aged out."));
        assertTrue(holds.release(id.value()));
        when(engagements.release(VillagerConversationHolds.HOLDER, id))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAUTHORIZED, "engagement_holder_mismatch", "Other holder."));
        assertFalse(holds.release(id.value()));
    }

    @Test
    void aHoldsStandingIsReadAndAnUnreadableOneHoldsNobodyBack() {
        VillagerConversationHolds reporting = holds;
        VillagerEngagementStatus held = new VillagerEngagementStatus(id, new ActorId(actor),
                VillagerConversationHolds.HOLDER, VillagerConversationHolds.REASON, Optional.of(player),
                VillagerEngagementState.ACTIVE, 1, 1_201, Optional.empty(), Optional.empty());
        when(engagements.status(id)).thenReturn(ApiResult.success(held.withPending(Optional.of("finishing_chest_trip"))));
        assertEquals(Standing.pending("finishing_chest_trip"), reporting.standing(id.value()));
        when(engagements.status(id)).thenReturn(ApiResult.success(held));
        assertEquals(Standing.EFFECTIVE, reporting.standing(id.value()));

        VillagerEngagementStatus over = new VillagerEngagementStatus(id, new ActorId(actor),
                VillagerConversationHolds.HOLDER, VillagerConversationHolds.REASON, Optional.of(player),
                VillagerEngagementState.EXPIRED, 1, 2, Optional.empty(), Optional.empty());
        when(engagements.status(id)).thenReturn(ApiResult.success(over));
        assertEquals(Standing.EFFECTIVE, reporting.standing(id.value()), "a hold that is over holds nobody back");
        assertTrue(reporting.observedStanding(id.value()).isEmpty(), "an expired owner cannot authorize an invitation");
        when(engagements.status(id))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "engagement_unknown", "Aged out."));
        assertEquals(Standing.EFFECTIVE, reporting.standing(id.value()));
        main.set(false);
        assertEquals(Standing.EFFECTIVE, reporting.standing(id.value()));
    }

    @Test
    void anEndNoticeIsPassedOnAndAHoldEndedWithoutOneIsHoldEnded() {
        VillagerEngagementStatus held = new VillagerEngagementStatus(id, new ActorId(actor),
                VillagerConversationHolds.HOLDER, VillagerConversationHolds.REASON, Optional.of(player),
                VillagerEngagementState.ACTIVE, 1, 1_201, Optional.empty(), Optional.empty());
        when(engagements.status(id)).thenReturn(ApiResult.success(held));
        assertEquals(Optional.empty(), holds.leaving(id.value()), "a hold that stands is not ending");

        when(engagements.status(id)).thenReturn(ApiResult.success(held.withLeaving(new VillagerEngagementLeaving(
                VillagerEngagementLeaving.FEEDS_NEIGHBOUR, "Declan", 500, 600))));
        assertEquals(Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.FEEDS_NEIGHBOUR, Optional.of("Declan"),
                600, 100)), holds.leaving(id.value()));
        when(engagements.status(id)).thenReturn(ApiResult.success(held.withLeaving(new VillagerEngagementLeaving(
                "talk_time_up", "", 500, 600))));
        assertEquals(Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.TALK_TIME_UP, Optional.empty(), 600, 100)),
                holds.leaving(id.value()), "no neighbour is named by a blank");

        VillagerEngagementStatus over = new VillagerEngagementStatus(id, new ActorId(actor),
                VillagerConversationHolds.HOLDER, VillagerConversationHolds.REASON, Optional.of(player),
                VillagerEngagementState.EXPIRED, 1, 2, Optional.empty(), Optional.empty());
        when(engagements.status(id)).thenReturn(ApiResult.success(over));
        assertEquals(ResidentHoldPort.HOLD_ENDED, holds.leaving(id.value()).orElseThrow().reasonCode());
        when(engagements.status(id))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "engagement_unknown", "Aged out."));
        assertEquals(Optional.empty(), holds.leaving(id.value()), "an unreadable status ends nothing");
        main.set(false);
        assertEquals(Optional.empty(), holds.leaving(id.value()));
    }

    private void assertRefused(ApiOutcome outcome, String code, Status expected) {
        when(engagements.engage(any())).thenReturn(ApiResult.failure(outcome, code, "Refused."));

        ResidentHoldPort.Result result = holds.hold(actor, player, 1_200);

        assertEquals(expected, result.status());
        assertEquals(code, result.code());
        assertTrue(result.holdId().isEmpty());
    }
}
