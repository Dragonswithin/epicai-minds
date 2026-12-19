package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Reads a resident's village from Villagers' public village snapshot ({@code residents().village}).
 *
 * <p>The village is the one the resident's own profile names by {@code villageKey}, so this
 * adapter can only ever answer for the village an actor lives in. Its extent is Villagers'
 * defended area, and each place keeps Villagers' label; a homestead keeps its owner's identity.
 * It adds the village's name and its nearest neighbour, read through
 * {@link VillagerVillageNames#neighbourhood}; a failure of that read leaves them out and keeps the
 * rest. Every call needs the server thread and the same enabled
 * Villagers API instance this adapter was built with, and any other refusal or failure answers
 * empty. Nothing is cached: Villagers' read is a snapshot of what it knows now.
 */
public final class VillagerVillagePlaces implements VillagePlacesPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /** @param available whether Villagers is still enabled and still provides {@code api} */
    public VillagerVillagePlaces(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public Optional<Village> villageOf(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return Optional.empty();
            }
            Optional<VillagerResidentProfile> profile = api.residents().byActor(new ActorId(actorId));
            if (profile.isEmpty()) {
                return Optional.empty();
            }
            ApiResult<VillagerVillageSnapshot> result = api.residents().village(profile.orElseThrow().villageKey());
            if (result == null || !result.succeeded()) {
                return Optional.empty();
            }
            VillagerVillageSnapshot snapshot = result.value().orElseThrow();
            VillagerVillageNames.Neighbourhood around = VillagerVillageNames.neighbourhood(api, snapshot.villageKey());
            return Optional.of(new Village(snapshot.center().worldId(), snapshot.center().x(), snapshot.center().y(),
                    snapshot.center().z(), snapshot.radiusBlocks(), snapshot.heightBlocks(), snapshot.alarmed(),
                    snapshot.places().stream().filter(place -> place.position().worldId().equals(snapshot.center().worldId()))
                            .map(place -> new Place(place.label(), place.position().x(), place.position().y(),
                                    place.position().z(), place.ownerIdentityId())).toList(),
                    around == null ? Optional.empty() : around.name(),
                    around == null ? Optional.empty() : around.nearest()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }
}
