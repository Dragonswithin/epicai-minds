package ai.epic.minds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StateService;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline consumer-boundary checks for thread admission, actor isolation, and unknown evidence.
 *
 * <p>Only public Core services are mocked; these tests start no server, inference client, or Core
 * runtime and make no claims about Core's own movement or physical-state implementation.
 */
final class ActorContextReaderTest {
    private final EpicAiCoreApi api = mock(EpicAiCoreApi.class);
    private final ActorService actors = mock(ActorService.class);
    private final StateService state = mock(StateService.class);
    private final ActorId actorId = ActorId.random();
    private final ActorSnapshot actor = mock(ActorSnapshot.class);
    private final ActorContextReader reader = new ActorContextReader(api, () -> true);

    @BeforeEach
    void existingActor() {
        when(api.apiVersion()).thenReturn(ApiVersion.CURRENT);
        when(api.actors()).thenReturn(actors);
        when(api.state()).thenReturn(state);
        when(actors.snapshot(actorId)).thenReturn(ApiResult.success(actor));
        when(actor.actorId()).thenReturn(actorId);
    }

    @Test
    void offThreadCaptureNeverTouchesCore() {
        ApiResult<ActorContext> result = new ActorContextReader(api, () -> false).capture(actorId);

        assertEquals(ApiOutcome.UNAVAILABLE, result.outcome());
        assertEquals("server_thread_required", result.code());
        verifyNoInteractions(api, actors, state);
    }

    @Test
    void incompatibleApiStopsBeforeActorReads() {
        when(api.apiVersion()).thenReturn(new ApiVersion(2, 122));

        assertEquals("core_api_incompatible", reader.capture(actorId).code());
        verify(api, never()).actors();
        verifyNoInteractions(actors, state);
    }

    @Test
    void core18CannotAdmitCarriedPhaseContextReads() {
        when(api.apiVersion()).thenReturn(new ApiVersion(3, 18));
        assertEquals("core_api_incompatible", reader.capture(actorId).code());
        verify(api, never()).actors();
        verify(api, never()).navigation();
        verifyNoInteractions(actors, state);
    }

    @Test
    void core21CannotAdmitAtomicBodyAndVisibleEquipmentReads() {
        when(api.apiVersion()).thenReturn(new ApiVersion(3, 21));
        assertEquals("core_api_incompatible", reader.capture(actorId).code());
        verify(api, never()).actors();
        verifyNoInteractions(actors, state);
    }

    @Test
    void core22CannotAdmitTheCaptionReleasePrivateSpeechDependency() {
        when(api.apiVersion()).thenReturn(new ApiVersion(3, 22));
        assertEquals("core_api_incompatible", reader.capture(actorId).code());
        verify(api, never()).actors();
        verifyNoInteractions(actors, state);
    }

    @Test
    void missingIdentityPreservesFailureAndDoesNotReadState() {
        when(actors.snapshot(actorId)).thenReturn(ApiResult.failure(
                ApiOutcome.NOT_FOUND, "actor_not_found", "Actor not registered."));

        ApiResult<ActorContext> result = reader.capture(actorId);

        assertEquals(ApiOutcome.NOT_FOUND, result.outcome());
        assertEquals("actor_not_found", result.code());
        verifyNoInteractions(state);
    }

    @Test
    void physicalAndHungerComeFromOneMatchingAtomicBodyReadWithoutLegacyQueries() {
        var body = java.util.UUID.randomUUID();
        var evidence = BodyEvidenceFixture.capture(actorId, body, java.util.UUID.randomUUID(),
                ai.epic.core.api.state.ActorPose.STANDING, ai.epic.core.api.state.MovementMedium.SHALLOW_WATER);
        when(actor.bindingAvailable()).thenReturn(true);
        when(actor.providerKey()).thenReturn(ai.epic.core.api.actor.ActorProviderKey.paperMannequin(body));
        var position = evidence.physical().position();
        when(actor.position()).thenReturn(java.util.Optional.of(position));
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.success(evidence));
        ActorContext context = reader.capture(actorId).value().orElseThrow();
        assertTrue(context.physical().succeeded(), "The implemented atomic body read must supply current physical state");
        assertSame(evidence.physical(), context.physical().value().orElseThrow());
        assertSame(evidence.hunger(), context.hunger().value().orElseThrow());
        verify(state).bodyEvidence(actorId);
        verify(state, never()).physical(actorId);
        verify(state, never()).hunger(actorId);
    }

    @Test
    void unavailableAtomicBodyMakesBothPhysicalSectionsUnknownWithoutLegacyFallback() {
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "actor_unbound", "No live body."));
        ActorContext context = reader.capture(actorId).value().orElseThrow();
        assertSame(actor, context.actor());
        assertEquals("actor_unbound", context.physical().code());
        assertEquals("actor_unbound", context.hunger().code());
        assertTrue(context.bodyEvidence().value().isEmpty());
        verify(state).bodyEvidence(actorId);
        verifyNoMoreInteractions(state);
    }

    @Test
    void wrongRegistryIdentityCannotContaminateMemory() {
        when(actor.actorId()).thenReturn(ActorId.random());

        assertEquals("core_actor_identity_mismatch", reader.capture(actorId).code());
        verifyNoInteractions(state);
    }

    @Test
    void aForeignAtomicBodyCannotSupplyEitherPhysicalSection() {
        var evidence = BodyEvidenceFixture.capture(ActorId.random(), java.util.UUID.randomUUID(),
                java.util.UUID.randomUUID(), ai.epic.core.api.state.ActorPose.STANDING,
                ai.epic.core.api.state.MovementMedium.SHALLOW_WATER);
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.success(evidence));
        ActorContext context = reader.capture(actorId).value().orElseThrow();
        assertEquals("core_body_identity_mismatch", context.physical().code());
        assertTrue(context.physical().value().isEmpty());
        assertTrue(context.hunger().value().isEmpty());
    }

    @Test
    void bodyReadExceptionIsBoundedAndCannotFallBackToUnjoinedPhysicalReads() {
        when(state.bodyEvidence(actorId)).thenThrow(new IllegalStateException("private provider detail"));
        ActorContext context = reader.capture(actorId).value().orElseThrow();
        assertEquals(ApiOutcome.FAILED, context.physical().outcome());
        assertEquals("core_body_read_failed", context.physical().code());
        assertEquals("Core could not provide the requested context section.", context.physical().message());
        assertEquals("core_body_read_failed", context.hunger().code());
        verify(state, never()).physical(actorId);
        verify(state, never()).hunger(actorId);
    }

    @Test
    void wrongBodyWorldAndUnavailableBindingMakeAtomicEvidenceUnknown() {
        var body = java.util.UUID.randomUUID();
        var evidence = BodyEvidenceFixture.capture(actorId, body, java.util.UUID.randomUUID(),
                ai.epic.core.api.state.ActorPose.CRAWLING, ai.epic.core.api.state.MovementMedium.AIR);
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.success(evidence));
        when(actor.bindingAvailable()).thenReturn(true);
        when(actor.providerKey()).thenReturn(ai.epic.core.api.actor.ActorProviderKey.paperMannequin(java.util.UUID.randomUUID()));
        assertEquals("core_body_binding_mismatch", reader.capture(actorId).value().orElseThrow().bodyEvidence().code());
        when(actor.providerKey()).thenReturn(ai.epic.core.api.actor.ActorProviderKey.paperMannequin(body));
        when(actor.position()).thenReturn(java.util.Optional.of(new ai.epic.core.api.WorldPosition(
                java.util.UUID.randomUUID(), "minecraft:overworld", 0, 64, 0, 0, 0)));
        assertEquals("core_body_binding_mismatch", reader.capture(actorId).value().orElseThrow().bodyEvidence().code());
        when(actor.position()).thenReturn(java.util.Optional.empty());
        when(actor.bindingAvailable()).thenReturn(false);
        assertEquals("core_body_binding_mismatch", reader.capture(actorId).value().orElseThrow().bodyEvidence().code());
    }

    @Test
    void mixedAtomicTicksAndAsynchronousReadAcceptanceStayUnknown() {
        var body = java.util.UUID.randomUUID();
        var original = BodyEvidenceFixture.capture(actorId, body, java.util.UUID.randomUUID(),
                ai.epic.core.api.state.ActorPose.STANDING, ai.epic.core.api.state.MovementMedium.AIR);
        when(actor.bindingAvailable()).thenReturn(true);
        when(actor.providerKey()).thenReturn(ai.epic.core.api.actor.ActorProviderKey.paperMannequin(body));
        var malformed = mock(ai.epic.core.api.state.BodyEvidenceSnapshot.class);
        when(malformed.actorId()).thenReturn(actorId);
        when(malformed.bodyId()).thenReturn(body);
        when(malformed.physical()).thenReturn(original.physical());
        when(malformed.hunger()).thenReturn(new HungerSnapshot(actorId, 12, 3, 0, true, 2001, Instant.EPOCH));
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.success(malformed));
        assertEquals("core_body_binding_mismatch", reader.capture(actorId).value().orElseThrow().bodyEvidence().code());
        when(state.bodyEvidence(actorId)).thenReturn(ApiResult.accepted(original));
        var context = reader.capture(actorId).value().orElseThrow();
        assertEquals("core_body_read_pending", context.physical().code());
        assertTrue(context.hunger().value().isEmpty());
        verify(state, never()).physical(actorId);
        verify(state, never()).hunger(actorId);
    }

    @Test
    void vehicleTripReadIsLoadedEvidenceOnlyAndForeignActorEvidenceFailsClosed() {
        var navigation = mock(ai.epic.core.api.navigation.NavigationService.class);
        var trip = mock(ai.epic.core.api.navigation.VehicleTripSnapshot.class);
        when(api.navigation()).thenReturn(navigation);
        when(navigation.vehicleTrip(actorId)).thenReturn(ApiResult.success(trip));
        when(trip.actorId()).thenReturn(actorId);
        assertSame(trip, reader.surroundings(actorId).value().orElseThrow().vehicleTrip().value().orElseThrow());
        verify(navigation).vehicleTrip(actorId);
        verifyNoMoreInteractions(navigation);
        when(trip.actorId()).thenReturn(ActorId.random());
        assertEquals("core_vehicle_trip_identity_mismatch", reader.surroundings(actorId).value().orElseThrow().vehicleTrip().code());
        assertEquals("server_thread_required", new ActorContextReader(api, () -> false).surroundings(actorId).code());
    }

    @Test
    void surroundingsSectionsFailIndependentlyAndCarryHeardSounds() {
        ai.epic.core.api.perception.PerceptionService perception = mock(ai.epic.core.api.perception.PerceptionService.class);
        ai.epic.core.api.inventory.InventoryService inventory = mock(ai.epic.core.api.inventory.InventoryService.class);
        when(api.perception()).thenReturn(perception);
        when(api.inventory()).thenReturn(inventory);
        ai.epic.core.api.perception.EnvironmentSnapshot environment = mock(ai.epic.core.api.perception.EnvironmentSnapshot.class);
        when(environment.actorId()).thenReturn(actorId);
        when(perception.environment(actorId)).thenReturn(ApiResult.success(environment));
        when(perception.scene(actorId)).thenThrow(new IllegalStateException("provider failure"));
        when(perception.landmarks(actorId)).thenReturn(ApiResult.failure(ApiOutcome.UNSUPPORTED, "no_perception", "No."));
        when(actors.activity(actorId)).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "actor_not_found", "No."));
        when(inventory.snapshot(actorId)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No."));
        ActorHearingLog.Heard steps = new ActorHearingLog.Heard("footsteps", java.util.Optional.empty(), 2.0, 1, 10,
                java.time.Instant.EPOCH);

        ActorSurroundings sensed = new ActorContextReader(api, () -> true, id -> java.util.List.of(steps))
                .surroundings(actorId).value().orElseThrow();
        assertTrue(sensed.environment().succeeded());
        assertEquals("core_scene_read_failed", sensed.scene().code());
        assertEquals("no_perception", sensed.landmarks().code());
        assertEquals("actor_not_found", sensed.activity().code());
        assertEquals("unbound", sensed.inventory().code());
        assertEquals(java.util.List.of(steps), sensed.heard());
        assertEquals("server_thread_required",
                new ActorContextReader(api, () -> false).surroundings(actorId).code());
    }
}
