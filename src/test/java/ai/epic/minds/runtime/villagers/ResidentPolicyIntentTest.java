package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.villagers.api.VillagerPolicyReservation;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.api.VillagerResidentService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Real consumer joins, without native actors or provider behavior tests. */
final class ResidentPolicyIntentTest {
    private final ActorId actor = ActorId.random();
    private final UUID character = UUID.randomUUID();
    private final UUID body = UUID.randomUUID();
    private final ActorSnapshot snapshot = mock(ActorSnapshot.class);
    private final PhysicalStateSnapshot physical = mock(PhysicalStateSnapshot.class);

    private ActorContext current(long tick, UUID currentBody) {
        when(snapshot.actorId()).thenReturn(actor);
        when(snapshot.bindingAvailable()).thenReturn(true);
        when(snapshot.providerKey()).thenReturn(ActorProviderKey.paperMannequin(currentBody));
        when(physical.actorId()).thenReturn(actor);
        when(physical.capturedTick()).thenReturn(tick);
        return new ActorContext(snapshot, ApiResult.success(physical),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "unknown", "Not read."), ApiResult.failure(ApiOutcome.UNAVAILABLE, "not_captured", "No atomic capture supplied."));
    }

    private ResidentPolicyIntent captured(List<String> reasons) {
        return new ResidentPolicyIntent(Optional.of(new ResidentPolicyIntent.Evidence(
                actor.value(), character, body, 100, reasons)));
    }

    @Test
    void actualOwnerReasonsRemainIntentWithoutAnInventedTargetOrPhysicalCause() {
        var result = captured(List.of("morning doorway recovery")).project(character, current(140, body));
        assertFalse(result.has("unknown"));
        assertTrue(result.get("meaning").getAsString().contains("not physical execution or location"));
        var reason = result.getAsJsonArray("reservations").get(0).getAsJsonObject();
        assertEquals("morning doorway recovery", reason.get("recorded_reason").getAsString());
        assertEquals("unknown", reason.get("intended_target").getAsString());
        for (UUID internal : List.of(actor.value(), character, body)) {
            assertFalse(result.toString().contains(internal.toString()));
        }
    }

    @Test
    void replacementCharacterBodyUnavailableBindingFutureAndStaleEvidenceAreUnknown() {
        var evidence = captured(List.of("work owner"));
        assertTrue(evidence.project(UUID.randomUUID(), current(100, body)).has("unknown"));
        assertTrue(evidence.project(character, current(100, UUID.randomUUID())).has("unknown"));
        assertTrue(evidence.project(character, current(99, body)).has("unknown"));
        assertTrue(evidence.project(character, current(141, body)).has("unknown"));
        var context = current(100, body);
        when(snapshot.bindingAvailable()).thenReturn(false);
        assertTrue(evidence.project(character, context).has("unknown"));
        assertTrue(ResidentPolicyIntent.UNKNOWN.project(character, context).has("unknown"));
    }

    @Test
    void successfulEmptyReadMeansOnlyNoRecordedReservationAndProviderFailureNeverMeansEmpty() {
        var service = mock(VillagerResidentService.class);
        when(service.policyActivity(actor)).thenReturn(ApiResult.success(new VillagerResidentPolicyActivity(
                actor, character, body, 100, List.of())));
        var result = ResidentPolicyIntent.read(service, actor, character).project(character, current(100, body));
        assertTrue(result.getAsJsonArray("reservations").isEmpty());
        assertTrue(result.get("empty_means").getAsString().contains("not proof of idleness"));
        when(service.policyActivity(actor)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "stale", "Unknown."));
        assertEquals(ResidentPolicyIntent.UNKNOWN, ResidentPolicyIntent.read(service, actor, character));
        when(service.policyActivity(actor)).thenReturn(ApiResult.success(new VillagerResidentPolicyActivity(
                actor, UUID.randomUUID(), body, 100,
                List.of(new VillagerPolicyReservation("old owner", Optional.empty())))));
        assertEquals(ResidentPolicyIntent.UNKNOWN, ResidentPolicyIntent.read(service, actor, character));
    }
}
