package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.VillageNamePort;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVillageDescription;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Reads a village's description from Villagers' public village service and stores the name a
 * model wrote for it there ({@code villages()}).
 *
 * <p>As the {@link VillageNamePort} it describes only the village a resident's own profile names
 * by {@code villageKey}, and gives with it the names of every other village on Villagers' roster,
 * so that a new name can be kept unlike them. {@link #store} writes a name only
 * to a village that has none: one named meanwhile keeps its name, which is answered instead.
 * For a change at somebody's word, {@link #names} reads every village on the roster one by one,
 * {@link #villageAt} finds the one whose extent holds a spot, among those Villagers can read now,
 * and {@link #rename} sets, replaces or clears a name outright.
 * Villagers keeps the name, moves it with the village should the village's key change, and
 * returns it on every village read; nothing is cached here.
 *
 * <p>{@link #neighbourhood} is the same read for {@link VillagerVillagePlaces}, which words a
 * resident's village for a conversation: the village's name and its nearest neighbour. It lives
 * here because this is the one class that names the village service's types. Every call needs the
 * server thread and the same enabled Villagers API instance this adapter was built with, and any
 * refusal or failure answers empty.
 */
public final class VillagerVillageNames implements VillageNamePort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerVillageNames(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public Optional<Facts> describe(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return Optional.empty();
            }
            Optional<VillagerResidentProfile> profile = api.residents().byActor(new ActorId(actorId));
            if (profile.isEmpty()) {
                return Optional.empty();
            }
            String key = profile.orElseThrow().villageKey();
            ApiResult<VillagerVillageDescription> read = api.villages().description(key);
            Optional<Map<String, Optional<String>>> names = names();
            if (read == null || !read.succeeded() || names.isEmpty()) {
                return Optional.empty();
            }
            VillagerVillageDescription village = read.value().orElseThrow();
            return Optional.of(new Facts(key, village.name(), village.biomeKey(), village.heightAboveSeaLevel(),
                    village.residents(), village.professions(), village.houses(), village.farmlandCells() > 0,
                    village.quarry(), village.wallColumns().filter(columns -> columns > 0).isPresent(),
                    village.bells() > 0, village.nearest().map(VillagerVillageNames::neighbour),
                    Standing.among(key, names.orElseThrow()).namesTaken()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<String> store(String villageKey, String name) {
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(name, "name");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return Optional.empty();
            }
            ApiResult<Optional<String>> standing = api.villages().name(villageKey);
            if (standing == null || !standing.succeeded()) {
                return Optional.empty();
            }
            if (standing.value().orElseThrow().isPresent()) {
                return standing.value().orElseThrow(); // Named meanwhile: a village is named once.
            }
            ApiResult<Optional<String>> stored =
                    api.villages().setName(VillagerVillageService.HOLDER, villageKey, Optional.of(name));
            return stored != null && stored.succeeded() ? stored.value().orElseThrow() : Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** Every village on the roster, in the roster's order. */
    @Override
    public Optional<Map<String, Optional<String>>> names() {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return Optional.empty();
            }
            Map<String, Optional<String>> names = new LinkedHashMap<>();
            for (VillagerResidentProfile resident : api.residents().residents()) {
                String key = resident.villageKey();
                if (names.containsKey(key)) {
                    continue;
                }
                ApiResult<Optional<String>> name = api.villages().name(key);
                if (name == null || !name.succeeded()) {
                    return Optional.empty();
                }
                names.put(key, name.value().orElseThrow());
            }
            return Optional.of(Collections.unmodifiableMap(names));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Standing> villageAt(UUID worldId, double x, double y, double z) {
        Objects.requireNonNull(worldId, "worldId");
        try {
            Map<String, Optional<String>> names = names().orElse(Map.of());
            for (String key : names.keySet()) {
                ApiResult<VillagerVillageSnapshot> read = api.residents().village(key);
                if (read == null || !read.succeeded()) {
                    continue;
                }
                VillagerVillageSnapshot village = read.value().orElseThrow();
                WorldPosition centre = village.center();
                if (village.contains(new WorldPosition(worldId, centre.worldKey(), x, y, z, 0.0F, 0.0F))) {
                    return Optional.of(Standing.among(key, names));
                }
            }
            return Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public boolean rename(String villageKey, Optional<String> name) {
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(name, "name");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return false;
            }
            ApiResult<Optional<String>> stored = api.villages().setName(VillagerVillageService.HOLDER, villageKey, name);
            return stored != null && stored.succeeded();
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /**
     * A village's name and nearest neighbour, as Villagers tells them now.
     *
     * @param name the name it has been given, if any
     * @param nearest the nearest other village Villagers knows of now
     */
    record Neighbourhood(Optional<String> name, Optional<VillagePlacesPort.Neighbour> nearest) {
        /** Nothing known: the answer for a village that cannot be described now. */
        static final Neighbourhood UNKNOWN = new Neighbourhood(Optional.empty(), Optional.empty());
    }

    /**
     * Reads a village's name and nearest neighbour. Server thread only; the caller has checked
     * that Villagers is available. When the village cannot be described
     * now, its stored name alone is answered.
     */
    static Neighbourhood neighbourhood(EpicAiVillagersApi api, String villageKey) {
        try {
            ApiResult<VillagerVillageDescription> read = api.villages().description(villageKey);
            if (read != null && read.succeeded()) {
                VillagerVillageDescription village = read.value().orElseThrow();
                return new Neighbourhood(village.name(), village.nearest().map(VillagerVillageNames::neighbour));
            }
            ApiResult<Optional<String>> name = api.villages().name(villageKey);
            return name != null && name.succeeded() ? new Neighbourhood(name.value().orElseThrow(), Optional.empty())
                    : Neighbourhood.UNKNOWN;
        } catch (RuntimeException | LinkageError failure) {
            return Neighbourhood.UNKNOWN;
        }
    }

    private static VillagePlacesPort.Neighbour neighbour(VillagerVillageDescription.Neighbour nearest) {
        return new VillagePlacesPort.Neighbour(nearest.name(), (int) Math.round(nearest.distanceBlocks()),
                nearest.direction());
    }
}
