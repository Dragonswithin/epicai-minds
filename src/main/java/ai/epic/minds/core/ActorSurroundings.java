package ai.epic.minds.core;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.navigation.VehicleTripSnapshot;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.LandmarkEvidence;
import ai.epic.core.api.perception.PerceptionSnapshot;
import java.util.List;
import java.util.Objects;

/**
 * Immutable Core evidence of what one actor's body senses and carries now, for dialogue.
 *
 * <p>{@link ActorContextReader#surroundings} captures each section independently on the server
 * thread. Every section keeps its own outcome: a failed or unsupported read stays a typed
 * failure and never reads as "nothing there". Each successful Core snapshot carries its own
 * capture time and is stale soon after (a scene after one second, an environment after one
 * second). The value holds no Bukkit objects and may be carried to background work.
 *
 * @param actorId the observing actor every successful section belongs to
 * @param environment weather, sky, dimension and day time at the body's feet
 * @param scene entities the body's eyes can see now
 * @param activity what Core is doing with the body now
 * @param vehicleTrip current physical trip evidence or precise not-active/unavailable outcome
 * @param inventory what the body carries and wears
 * @param landmarks remembered beds, storage, workstations, doors, bells and structures
 * @param heard notable sounds of the last minute from {@link ActorHearingLog}, newest first; empty
 *     when the actor was not near a player or heard nothing notable
 */
public record ActorSurroundings(
        ActorId actorId,
        ApiResult<EnvironmentSnapshot> environment,
        ApiResult<PerceptionSnapshot> scene,
        ApiResult<ActorActivity> activity,
        ApiResult<VehicleTripSnapshot> vehicleTrip,
        ApiResult<InventorySnapshot> inventory,
        ApiResult<List<LandmarkEvidence>> landmarks,
        List<ActorHearingLog.Heard> heard
) {
    /** Rejects absent sections and successful evidence attributed to a different actor. */
    public ActorSurroundings {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(scene, "scene");
        Objects.requireNonNull(activity, "activity");
        Objects.requireNonNull(vehicleTrip, "vehicleTrip");
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(landmarks, "landmarks");
        heard = List.copyOf(heard);
        requireOwner(actorId, environment.value().map(EnvironmentSnapshot::actorId).orElse(actorId), "environment");
        requireOwner(actorId, scene.value().map(PerceptionSnapshot::actorId).orElse(actorId), "scene");
        requireOwner(actorId, activity.value().map(ActorActivity::actorId).orElse(actorId), "activity");
        requireOwner(actorId, vehicleTrip.value().map(VehicleTripSnapshot::actorId).orElse(actorId), "vehicle trip");
        requireOwner(actorId, inventory.value().map(InventorySnapshot::actorId).orElse(actorId), "inventory");
    }

    private static void requireOwner(ActorId expected, ActorId actual, String section) {
        if (!expected.equals(actual)) {
            throw new IllegalArgumentException(section + " evidence belongs to another actor");
        }
    }
}
