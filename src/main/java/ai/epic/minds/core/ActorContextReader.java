package ai.epic.minds.core;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiVersion;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.LandmarkEvidence;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.BodyEvidenceSnapshot;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Captures bounded, read-only Core evidence for EpicAI-Minds' memory and language work.
 *
 * <p>The caller supplies the current {@link EpicAiCoreApi} service and a server-thread check.
 * {@link #capture} performs one registry read and, when identity exists, one atomic
 * body read supplying physical, hunger and geometry. It never creates, adopts, moves, holds, or removes actors, loads chunks, submits
 * inference, subscribes to Core events, or stores snapshots. The returned
 * {@link ActorContext} is safe to pass to background work; all capture calls stay on the server
 * thread. The caller owns scheduling and service-registration lifetime.
 *
 * <p>{@link #surroundings} is the separate, heavier dialogue read: environment, visible scene,
 * current activity, inventory, remembered landmarks and the sounds the optional
 * {@link ActorHearingLog} kept. The landmark read makes Core observe
 * from the eyes (up to 128 sight lines), so it is not part of {@link #capture}.
 *
 * <p>A missing actor fails the entire capture. An unavailable atomic body read leaves physical,
 * hunger and geometry unavailable together, allowing memory work about an unbound actor without inventing live
 * facts. Provider exceptions and identity mismatches become bounded failure codes instead of
 * leaking another actor's evidence or exception text into a prompt.
 */
public final class ActorContextReader {
    /**
     * The Core API EpicAI-Minds runs against: 3.23 for captured-private speech audience/expiry safety
     * in the Villagers-owned overhead path used by the caption release; Minds controls no labels.
     * 3.22 added atomic current-body evidence and observer-qualified visible equipment.
     * 3.19's carried-boat trip phases distinguish
     * preparation/placement/recovery pending or unresolved without inferring material success.
     * 3.18 added read-only loaded vehicle-trip evidence for boarding/riding/walk-on. 3.17's typed craft/entity-interaction/activity
     * fields tell its current work without claiming completion. 3.11 added {@code EpicAiCoreApi.worlds()}, by
     * whose replacements of the main world a start in a new world empties this plugin's
     * world-bound tables ({@code JdbcWorldReset}); 3.2 added {@code WorldActionKind.FISH}, from whose
     * receipts a resident remembers what it caught ({@code CatchMemoryPolicy}); 3.0 removed every
     * constructor kept for an older caller (no old code). Of what this plugin reads, 2.122 added
     * {@code PlayerBlockActivity.playerId},
     * by which a resident learns who built in its village without an account name being read (2.120
     * added {@code EpicAiCoreApi.economy()}, from which what a resident asks for talk is priced, 2.107 added
     * {@code CoreEventDetail.WitnessedBlockActivity}, from which a resident remembers a player it
     * saw building, 2.106 added {@code EnvironmentSnapshot.biomeKey}, from which it knows the kind
     * of country it stands in, 2.85 the {@code ActorProviderKey.paperMannequin} private dialogue matches
     * the targeted body by, and 2.11 the {@code perception().sightLine} it also uses). The plugin
     * refuses to enable below it, and this reader rechecks it because Core's service can be
     * replaced.
     */
    public static final ApiVersion REQUIRED_API = new ApiVersion(3, 23);

    private final EpicAiCoreApi api;
    private final BooleanSupplier serverThread;
    private final Function<ActorId, List<ActorHearingLog.Heard>> hearing;

    /** Binds read access only; construction performs no Core or Paper operations. */
    public ActorContextReader(EpicAiCoreApi api, BooleanSupplier serverThread) {
        this(api, serverThread, ignored -> List.of());
    }

    /** Adds the sounds an {@link ActorHearingLog} kept for each actor to {@link #surroundings}. */
    public ActorContextReader(EpicAiCoreApi api, BooleanSupplier serverThread,
                              Function<ActorId, List<ActorHearingLog.Heard>> hearing) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.hearing = Objects.requireNonNull(hearing, "hearing");
    }

    /**
     * Captures context for an existing stable Core identity without acquiring control authority.
     *
     * @param actorId Core identity supplied by the actor's consumer, never a provider entity UUID
     * @return actor evidence with one atomic body outcome, or a typed registry/admission failure
     */
    public ApiResult<ActorContext> capture(ActorId actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Actor context capture requires the Paper server thread.");
        }
        try {
            if (!api.apiVersion().supports(REQUIRED_API)) {
                return ApiResult.failure(ApiOutcome.UNSUPPORTED, "core_api_incompatible",
                        "Actor context requires EpicAI Core API " + REQUIRED_API.major() + "." + REQUIRED_API.minor()
                                + " or a compatible minor version.");
            }
        } catch (RuntimeException exception) {
            return failedRead("version");
        }

        ApiResult<ActorSnapshot> actor = read(
                actorId, "actor", () -> api.actors().snapshot(actorId), ActorSnapshot::actorId);
        if (!actor.succeeded()) {
            return ApiResult.failure(actor.outcome(), actor.code(), actor.message());
        }
        ApiResult<BodyEvidenceSnapshot> body = read(actorId, "body", () -> api.state().bodyEvidence(actorId),
                BodyEvidenceSnapshot::actorId);
        ActorSnapshot identity = actor.value().orElseThrow();
        if (body.succeeded() && !matchesBody(identity, body.value().orElseThrow())) {
            body = ApiResult.failure(ApiOutcome.FAILED, "core_body_binding_mismatch",
                    "Core body evidence does not match the current registry binding, world or capture tick.");
        }
        ApiResult<PhysicalStateSnapshot> physical = body.succeeded()
                ? ApiResult.success(body.value().orElseThrow().physical())
                : ApiResult.failure(body.outcome(), body.code(), body.message());
        ApiResult<HungerSnapshot> hunger = body.succeeded()
                ? ApiResult.success(body.value().orElseThrow().hunger())
                : ApiResult.failure(body.outcome(), body.code(), body.message());
        return ApiResult.success(new ActorContext(identity, physical, hunger, body));
    }

    /**
     * Captures what the body senses and carries now; each section fails independently.
     * Server thread only, and the caller has already confirmed the actor exists.
     *
     * @param actorId Core identity of a bound actor
     * @return the sections, or {@code server_thread_required} off the server thread
     */
    public ApiResult<ActorSurroundings> surroundings(ActorId actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Actor surroundings capture requires the Paper server thread.");
        }
        ApiResult<EnvironmentSnapshot> environment = read(actorId, "environment",
                () -> api.perception().environment(actorId), EnvironmentSnapshot::actorId);
        ApiResult<PerceptionSnapshot> scene = read(actorId, "scene",
                () -> api.perception().scene(actorId), PerceptionSnapshot::actorId);
        ApiResult<ActorActivity> activity = read(actorId, "activity",
                () -> api.actors().activity(actorId), ActorActivity::actorId);
        var vehicleTrip = read(actorId, "vehicle_trip", () -> api.navigation().vehicleTrip(actorId),
                ai.epic.core.api.navigation.VehicleTripSnapshot::actorId);
        ApiResult<InventorySnapshot> inventory = read(actorId, "inventory",
                () -> api.inventory().snapshot(actorId), InventorySnapshot::actorId);
        ApiResult<List<LandmarkEvidence>> landmarks = read(actorId, "landmarks",
                () -> api.perception().landmarks(actorId), ignored -> actorId);
        List<ActorHearingLog.Heard> heard;
        try {
            heard = hearing.apply(actorId);
        } catch (RuntimeException failure) {
            heard = List.of();
        }
        return ApiResult.success(new ActorSurroundings(actorId, environment, scene, activity, vehicleTrip, inventory, landmarks, heard));
    }

    private static boolean matchesBody(ActorSnapshot actor, BodyEvidenceSnapshot body) {
        if (!actor.bindingAvailable() || !ActorProviderKey.paperMannequin(body.bodyId()).equals(actor.providerKey())
                || !actor.actorId().equals(body.physical().actorId()) || !actor.actorId().equals(body.hunger().actorId())
                || body.physical().capturedTick() != body.hunger().capturedTick()
                || body.stillness().throughTick() != body.physical().capturedTick()) {
            return false;
        }
        return actor.position().map(position -> position.worldId().equals(body.physical().position().worldId())
                && position.worldKey().equals(body.physical().position().worldKey())).orElse(true);
    }

    private static <T> ApiResult<T> read(
            ActorId requestedActor,
            String section,
            Supplier<ApiResult<T>> source,
            Function<T, ActorId> identity
    ) {
        try {
            ApiResult<T> result = Objects.requireNonNull(source.get(), "Core read result");
            if (result.outcome() == ApiOutcome.ACCEPTED) {
                return ApiResult.failure(ApiOutcome.FAILED, "core_" + section + "_read_pending",
                        "Core returned asynchronous acceptance for an immediate context read.");
            }
            if (result.succeeded()
                    && !requestedActor.equals(identity.apply(result.value().orElseThrow()))) {
                return ApiResult.failure(ApiOutcome.FAILED, "core_" + section + "_identity_mismatch",
                        "Core returned context evidence for a different actor.");
            }
            return result;
        } catch (RuntimeException exception) {
            return failedRead(section);
        }
    }

    private static <T> ApiResult<T> failedRead(String section) {
        return ApiResult.failure(ApiOutcome.FAILED, "core_" + section + "_read_failed",
                "Core could not provide the requested context section.");
    }
}
