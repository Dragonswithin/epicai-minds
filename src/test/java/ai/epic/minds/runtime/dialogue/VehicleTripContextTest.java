package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.*;
import ai.epic.minds.core.ActorSurroundings;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Public immutable evidence only; no prediction, native simulation, identifiers or authority enter a prompt. */
final class VehicleTripContextTest {
    private final ActorId actor = ActorId.random();
    private final UUID world = UUID.randomUUID();
    private final WorldPosition position = new WorldPosition(world, "epicai:flat", 4, 64, 7, 0, 0);

    @Test void everyActualPhaseKeepsItsOwnLiteralMeaningWithoutPromotingBoardingToRidingOrSuccess() {
        for (var phase : VehicleTripPhase.values()) {
            var trip = trip(actor, phase, Optional.empty());
            var json = VehicleTripContext.of(ApiResult.success(trip));
            assertEquals(phase.name().toLowerCase(Locale.ROOT), json.get("phase").getAsString());
            assertEquals("boat", json.get("kind").getAsString());
            assertFalse(json.get("vehicle_position_known").getAsBoolean());
            assertEquals(9, json.get("captured_tick").getAsLong());
            for (UUID id : List.of(actor.value(), world, trip.riderBodyId(), trip.vehicleEntityId(), trip.requestId().value())) {
                assertFalse(json.toString().contains(id.toString()));
            }
            assertFalse(json.has("goal")); assertFalse(json.has("grant")); assertFalse(json.has("success"));
        }
    }

    @Test void carriedPendingOrUnresolvedPhasesNeverBecomeMaterialOutcomeOrExposeOwnerPermission() {
        var permission = new CarriedBoatPermission("PRIVATE_OWNER_PURPOSE", java.time.Instant.parse("2030-01-01T00:00:00Z"));
        var grant = new VehicleTravelGrant(java.util.Set.of(VehicleTravelKind.CHEST_BOAT), Optional.of(permission));
        for (var phase : List.of(VehicleTripPhase.PREPARING_BOAT, VehicleTripPhase.PLACING_BOAT, VehicleTripPhase.RECOVERING_BOAT)) {
            var trip = new VehicleTripSnapshot(actor, NavigationRequestId.random(), UUID.randomUUID(), UUID.randomUUID(),
                    VehicleTravelKind.CHEST_BOAT, phase, position, Optional.empty(), Optional.empty(), Optional.empty(), grant, 9);
            var json = VehicleTripContext.of(ApiResult.success(trip));
            assertEquals(phase.name().toLowerCase(Locale.ROOT), json.get("phase").getAsString());
            assertFalse(json.get("vehicle_position_known").getAsBoolean());
            assertEquals(java.util.Set.of("phase", "kind", "vehicle_position_known", "captured_tick"), json.keySet());
            assertFalse(json.toString().contains(permission.purposeCode()));
            assertFalse(json.toString().contains(permission.expiresAt().toString()));
            assertFalse(json.toString().contains(trip.vehicleEntityId().toString()));
            assertFalse(json.has("placed")); assertFalse(json.has("recovered")); assertFalse(json.has("refund"));
        }
    }

    @Test void actualLoadedPositionAvailabilityDoesNotRevealCoordinatesOrGrantAnything() {
        var json = VehicleTripContext.of(ApiResult.success(trip(actor, VehicleTripPhase.RIDING, Optional.of(position))));
        assertTrue(json.get("vehicle_position_known").getAsBoolean());
        assertFalse(json.has("x")); assertFalse(json.has("vehicle_id"));
    }

    @Test void noCurrentTripAndUnreadableTripStayTypedUnknownNeverAnInventedOnFootPhase() {
        for (var outcome : List.of(ApiOutcome.NOT_FOUND, ApiOutcome.UNAVAILABLE)) {
            var json = VehicleTripContext.of(ApiResult.failure(outcome, "trip_unavailable", "private native detail"));
            assertEquals("trip_unavailable", json.get("unknown").getAsString());
            assertFalse(json.has("phase")); assertFalse(json.has("vehicle_position_known"));
            assertFalse(json.toString().contains("private native"));
        }
    }

    @Test void capturedSurroundingsRejectForeignActorTripEvidence() {
        assertThrows(IllegalArgumentException.class, () -> new ActorSurroundings(actor,
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "absent", "No environment"),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "absent", "No scene"),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "absent", "No activity"),
                ApiResult.success(trip(ActorId.random(), VehicleTripPhase.BOARDING, Optional.empty())),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "absent", "No inventory"),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "absent", "No landmarks"), List.of()));
    }

    private VehicleTripSnapshot trip(ActorId id, VehicleTripPhase phase, Optional<WorldPosition> actual) {
        return new VehicleTripSnapshot(id, NavigationRequestId.random(), UUID.randomUUID(), UUID.randomUUID(),
                VehicleTravelKind.BOAT, phase, position, actual, Optional.empty(), Optional.empty(), VehicleTravelGrant.none(), 9);
    }
}
