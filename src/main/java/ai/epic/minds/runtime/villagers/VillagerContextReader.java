package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentActivity;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagersApiVersion;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Reads Villagers character context for EpicAI-Minds without acquiring behavior authority.
 *
 * <p>Each server-thread capture checks availability and API compatibility before provider reads.
 * Actor capture resolves one current roster profile, requests one activity snapshot and lists up to
 * {@link VillagerMindContext#MAX_NEIGHBOURS} fellow residents of its village and reads its wishlist.
 * A failed or malformed wishlist read keeps the profile and becomes an unknown
 * {@link VillagerMindContext.Wishlist} with a bounded code. Entity
 * capture first resolves the reconciliation index, then recaptures its actor from the current
 * roster and rejects different actor or character identity. A cached entity index is never body
 * liveness evidence. The current roster supplies character identity, name,
 * profession, and gender without local classification or defaults; cached
 * activity must match both that identity and the requested actor before any evidence is
 * returned. Absent activity remains explicitly unknown, including a provider's NOT_FOUND
 * result for an unloaded resident. Provider exceptions become generic unavailable outcomes;
 * exception messages and provider result messages are never copied into context. Event
 * attribution ({@link #residentAt}) compares the profile's {@code createdAtMillis} with the
 * event time so replayed events never reach a replacement character. {@link #roster} lists every
 * recorded resident by name and ids for an operator's question.
 *
 * <p>The caller owns scheduling and supplies a service-availability check when retaining this
 * reader across provider lifecycle changes. The two-argument constructor leaves availability
 * entirely with the caller. This reader retains no snapshots,
 * starts no background work, and does not subscribe to events, hold residents, bind memories,
 * or publish dialogue. Profile existence and cached activity are not liveness or publication
 * authority.
 */
public final class VillagerContextReader {
    /**
     * The Villagers API this plugin is built for: every adapter in this package uses its types, and
     * a Villagers of another major, or an older minor, is refused whole rather than met halfway.
     * API 6 removes caller consent and supplies owner-issued one-use player approvals.
     * API 5.2 supplies the optional, synchronous literal-warning presentation receipt.
     * API 3.17 keeps returning-home talk available and refuses the bedless guest night exception.
     */
    static final VillagersApiVersion REQUIRED_API = new VillagersApiVersion(6, 0);

    private static final VillagersApiVersion HOME_STORAGE_API = new VillagersApiVersion(6, 8);

    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /** Binds read access with caller-owned availability; construction performs no service calls. */
    public VillagerContextReader(EpicAiVillagersApi api, BooleanSupplier serverThread) {
        this(api, serverThread, () -> true);
    }

    /**
     * Binds read access with a main-thread availability gate for the captured provider instance.
     * Construction performs no calls; unavailable captures never read the retained provider.
     */
    public VillagerContextReader(
            EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    /**
     * Captures a roster character and optional activity on the Paper server thread.
     *
     * @param actorId Core actor UUID, distinct from the Villagers character UUID
     * @return character context, or a typed failure for admission, identity, or provider failure
     */
    public ApiResult<VillagerMindContext> capture(UUID actorId) {
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Villagers context capture requires the Paper server thread.");
        }
        if (actorId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "actor_required",
                    "A Core actor UUID is required.");
        }
        try {
            if (!available.getAsBoolean()) {
                return unavailable("villagers_service_unavailable");
            }
            var version = api.apiVersion();
            if (!version.supports(REQUIRED_API)) {
                return ApiResult.failure(ApiOutcome.UNSUPPORTED, "villagers_api_incompatible",
                        "Villagers context requires API " + REQUIRED_API.major() + "." + REQUIRED_API.minor()
                                + " or a compatible minor version.");
            }
            ActorId requestedActor = new ActorId(actorId);
            VillagerResidentService residents = api.residents();
            Optional<VillagerResidentProfile> found = residents.byActor(requestedActor);
            if (found.isEmpty()) {
                return ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_resident_not_found",
                        "No recorded Villagers character exists for this actor.");
            }
            VillagerResidentProfile profile = found.orElseThrow();
            if (!requestedActor.equals(profile.actorId())) {
                return identityMismatch("villagers_profile_actor_mismatch");
            }
            ApiResult<VillagerResidentActivity> observed = readActivity(residents, requestedActor);
            Optional<VillagerMindContext.Activity> activity = Optional.empty();
            if (observed.succeeded()) {
                VillagerResidentActivity value = observed.value().orElseThrow();
                if (!requestedActor.equals(value.actorId())
                        || !profile.identityId().equals(value.identityId())) {
                    return identityMismatch("villagers_activity_identity_mismatch");
                }
                activity = Optional.of(new VillagerMindContext.Activity(
                        value.lifecycleState().name(), value.bodyPresent(), value.phase().name(),
                        value.onDuty(), value.occupation().name(), value.capturedTick(),
                        value.visitTarget().map(Enum::name), value.inBed()));
            }
            return ApiResult.success(new VillagerMindContext(
                    actorId, profile.identityId(), profile.identityName(), profile.professionId(),
                    profile.genderId(), profile.villageKey(), profile.scheduleKind().name(), activity,
                    observed.outcome(), observed.code(), profile.professionDisplayName(),
                    neighbours(residents, profile), wishlist(residents, requestedActor),
                    Optional.of(Instant.ofEpochMilli(profile.createdAtMillis())),
                    ResidentPolicyIntent.read(residents, requestedActor, profile.identityId()),
                    version.supports(HOME_STORAGE_API) ? ResidentHomeStorage.read(residents, requestedActor, profile.identityId())
                            : Optional.empty()));
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("villagers_context_unavailable");
        }
    }

    /**
     * Names the character an actor-slot event belongs to: the slot's current character, but only
     * when it was recorded at or before the event. An older event belonged to a replaced character
     * and is {@code NOT_FOUND} ({@code villagers_character_newer_than_event}), so replay can never
     * give a replacement its predecessor's experiences. Server thread only.
     *
     * @param actorId Core actor UUID the event names
     * @param occurredAt when the event happened
     * @return the character and its name, {@code NOT_FOUND} for no or a newer character, else a typed failure
     */
    public ApiResult<AttributedResident> residentAt(UUID actorId, Instant occurredAt) {
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Villagers context capture requires the Paper server thread.");
        }
        if (actorId == null || occurredAt == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "actor_required",
                    "A Core actor UUID and event time are required.");
        }
        try {
            if (!available.getAsBoolean()) {
                return unavailable("villagers_service_unavailable");
            }
            if (!api.apiVersion().supports(REQUIRED_API)) {
                return ApiResult.failure(ApiOutcome.UNSUPPORTED, "villagers_api_incompatible",
                        "Villagers context requires API " + REQUIRED_API.major() + "." + REQUIRED_API.minor()
                                + " or a compatible minor version.");
            }
            ActorId requestedActor = new ActorId(actorId);
            Optional<VillagerResidentProfile> found = api.residents().byActor(requestedActor);
            if (found.isEmpty()) {
                return ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_resident_not_found",
                        "No recorded Villagers character exists for this actor.");
            }
            VillagerResidentProfile profile = found.orElseThrow();
            if (!requestedActor.equals(profile.actorId())) {
                return identityMismatch("villagers_profile_actor_mismatch");
            }
            if (profile.createdAtMillis() > occurredAt.toEpochMilli()) {
                return ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_character_newer_than_event",
                        "The actor's current character was recorded after the event.");
            }
            return ApiResult.success(new AttributedResident(profile.identityId(), profile.identityName()));
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("villagers_context_unavailable");
        }
    }

    /**
     * Resolves an indexed Paper body to fresh roster context without asserting that body is alive.
     *
     * <p>The entity index can lag reconciliation or retain an unbound body. Its actor/character
     * pair must agree with a fresh {@link #capture(UUID)}; only that fresh capture supplies names
     * and other facts. Publication callers must independently check current Core/Paper binding,
     * liveness and proximity on the server thread.
     *
     * @param entityId Paper body UUID, distinct from actor and character identity
     * @return current character context, a typed missing entity, or a generic capture failure
     */
    public ApiResult<VillagerMindContext> captureEntity(UUID entityId) {
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Villagers context capture requires the Paper server thread.");
        }
        if (entityId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "entity_required",
                    "A Paper entity UUID is required.");
        }
        try {
            if (!available.getAsBoolean()) {
                return unavailable("villagers_service_unavailable");
            }
            if (!api.apiVersion().supports(REQUIRED_API)) {
                return ApiResult.failure(ApiOutcome.UNSUPPORTED, "villagers_api_incompatible",
                        "Villagers context requires API " + REQUIRED_API.major() + "." + REQUIRED_API.minor()
                                + " or a compatible minor version.");
            }
            Optional<VillagerResidentProfile> found = api.residents().byEntity(entityId);
            if (found.isEmpty()) {
                return ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_entity_not_found",
                        "No Villagers character is indexed for this entity.");
            }
            VillagerResidentProfile indexed = found.orElseThrow();
            UUID actorId = indexed.actorId().value();
            UUID characterId = Objects.requireNonNull(indexed.identityId(), "indexed character");
            ApiResult<VillagerMindContext> captured = capture(actorId);
            if (!captured.succeeded()) {
                return captured;
            }
            VillagerMindContext current = captured.value().orElseThrow();
            if (!actorId.equals(current.actorId()) || !characterId.equals(current.characterId())) {
                return identityMismatch("villagers_entity_identity_mismatch");
            }
            return captured;
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("villagers_context_unavailable");
        }
    }

    /**
     * Every resident Villagers has recorded, in Villagers' order; recorded is not proof of life.
     * Server thread only.
     *
     * @return the residents, or a typed failure while Villagers is absent, too old or cannot answer
     */
    public ApiResult<List<RosterResident>> roster() {
        if (!serverThread.getAsBoolean()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                    "Villagers context capture requires the Paper server thread.");
        }
        try {
            if (!available.getAsBoolean()) {
                return unavailable("villagers_service_unavailable");
            }
            if (!api.apiVersion().supports(REQUIRED_API)) {
                return ApiResult.failure(ApiOutcome.UNSUPPORTED, "villagers_api_incompatible",
                        "Villagers context requires API " + REQUIRED_API.major() + "." + REQUIRED_API.minor()
                                + " or a compatible minor version.");
            }
            return ApiResult.success(api.residents().residents().stream().map(profile -> new RosterResident(
                    profile.identityId(), profile.actorId().value(), profile.identityName(),
                    profile.professionDisplayName(), profile.villageKey())).toList());
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("villagers_context_unavailable");
        }
    }

    /** The village's other recorded residents in bed-slot order; a failed read is no neighbours. */
    private static List<VillagerMindContext.Neighbour> neighbours(
            VillagerResidentService residents, VillagerResidentProfile self) {
        List<VillagerResidentProfile> village;
        try {
            village = residents.residentsOf(self.villageKey());
        } catch (RuntimeException failure) {
            return List.of();
        }
        List<VillagerMindContext.Neighbour> neighbours = new ArrayList<>();
        for (VillagerResidentProfile other : village == null ? List.<VillagerResidentProfile>of() : village) {
            if (neighbours.size() == VillagerMindContext.MAX_NEIGHBOURS) {
                break;
            }
            if (!other.identityId().equals(self.identityId())) {
                neighbours.add(new VillagerMindContext.Neighbour(
                        other.identityId(), other.identityName(), other.professionDisplayName()));
            }
        }
        return neighbours;
    }

    /** The resident's wishes, needs first and bounded; any read failure stays an unknown outcome. */
    private static VillagerMindContext.Wishlist wishlist(VillagerResidentService residents, ActorId actorId) {
        try {
            ApiResult<List<VillagerWish>> read = Objects.requireNonNull(
                    residents.wishlist(actorId), "wishlist result");
            if (read.outcome() == ApiOutcome.ACCEPTED) {
                return unknownWishlist("villagers_wishlist_pending");
            }
            if (!read.succeeded()) {
                return new VillagerMindContext.Wishlist(read.outcome(), read.code(), List.of());
            }
            List<VillagerMindContext.Wish> wishes = read.value().orElseThrow().stream()
                    .sorted(Comparator.comparing(wish -> wish.kind() != VillagerWishKind.NEED))
                    .limit(VillagerMindContext.Wishlist.MAX_WISHES)
                    .map(wish -> new VillagerMindContext.Wish(wish.kind() == VillagerWishKind.NEED,
                            wish.purpose().name(),
                            wish.accepted().stream().limit(VillagerMindContext.Wish.MAX_ITEMS)
                                    .map(ItemKey::value).toList(),
                            wish.wanted(), wish.held(), wish.reason()))
                    .toList();
            return new VillagerMindContext.Wishlist(ApiOutcome.SUCCESS, read.code(), wishes);
        } catch (IllegalArgumentException failure) {
            return unknownWishlist("villagers_wishlist_invalid");
        } catch (RuntimeException | LinkageError failure) {
            return unknownWishlist("villagers_wishlist_unavailable");
        }
    }

    private static VillagerMindContext.Wishlist unknownWishlist(String code) {
        return new VillagerMindContext.Wishlist(ApiOutcome.UNAVAILABLE, code, List.of());
    }

    private static ApiResult<VillagerResidentActivity> readActivity(
            VillagerResidentService residents, ActorId actorId
    ) {
        try {
            ApiResult<VillagerResidentActivity> result = Objects.requireNonNull(
                    residents.activity(actorId), "activity result");
            if (result.outcome() == ApiOutcome.ACCEPTED) {
                return unavailable("villagers_activity_pending");
            }
            return result;
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("villagers_activity_unavailable");
        }
    }

    private static <T> ApiResult<T> identityMismatch(String code) {
        return ApiResult.failure(ApiOutcome.CONFLICT, code,
                "Villagers returned evidence for a different actor or character.");
    }

    private static <T> ApiResult<T> unavailable(String code) {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, code,
                "Villagers could not provide the requested context evidence.");
    }
}
