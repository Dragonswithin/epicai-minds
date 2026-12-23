package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.VillageNamePort;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerVillageDescription;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that {@link VillagerVillageNames} describes only the village a resident's own
 * profile names, gathers the other villages' names from the roster, names only a village that has
 * no name, reads every village with its name, finds for an operator the one that holds a spot, sets
 * or clears a name outright, and answers nothing when it cannot read. Villagers' API is mocked; what
 * it holds of a village and how it keeps a name are not exercised.
 */
final class VillagerVillageNamesTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerResidentService residents = mock(VillagerResidentService.class);
    private final VillagerVillageService villages = mock(VillagerVillageService.class);
    private final UUID actor = UUID.randomUUID();
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerVillageNames names = new VillagerVillageNames(api, () -> serverThread, () -> available);

    @BeforeEach
    void threeVillagesOfWhichOneIsNamed() {
        when(api.residents()).thenReturn(residents);
        when(api.villages()).thenReturn(villages);
        VillagerResidentProfile mara = profile("north");
        // Built before it is stubbed: a mock made inside another stubbing would leave that one unfinished.
        List<VillagerResidentProfile> roster = List.of(mara, profile("north"), profile("south"), profile("east"));
        when(residents.byActor(new ActorId(actor))).thenReturn(Optional.of(mara));
        when(residents.residents()).thenReturn(roster);
        when(villages.name("north")).thenReturn(ApiResult.success(Optional.empty()));
        when(villages.name("south")).thenReturn(ApiResult.success(Optional.of("Dry Creek")));
        when(villages.name("east")).thenReturn(ApiResult.success(Optional.empty()));
        when(villages.description("north")).thenReturn(ApiResult.success(description(Optional.empty())));
    }

    @Test
    void aResidentsOwnVillageIsDescribedInPlainFactsWithTheNamesOtherVillagesHave() {
        VillageNamePort.Facts facts = names.describe(actor).orElseThrow();

        Map<String, Integer> trades = new LinkedHashMap<>();
        trades.put("farmer", 3);
        trades.put("guard", 2);
        assertEquals(new VillageNamePort.Facts("north", Optional.empty(), "minecraft:taiga", 23, 9, trades,
                Optional.of(6), true, true, false, true,
                Optional.of(new VillagePlacesPort.Neighbour(Optional.of("Dry Creek"), 412, "south-east")),
                List.of("Dry Creek")), facts);
    }

    @Test
    void aNameIsGivenOnlyToAVillageThatHasNone() {
        when(villages.setName(VillagerVillageService.HOLDER, "north", Optional.of("Pinewatch")))
                .thenReturn(ApiResult.success(Optional.of("Pinewatch")));
        assertEquals(Optional.of("Pinewatch"), names.store("north", "Pinewatch"));

        assertEquals(Optional.of("Dry Creek"), names.store("south", "Marrowfield"), "a named village keeps its name");
        verify(villages, never()).setName(any(), any(), org.mockito.ArgumentMatchers.eq(Optional.of("Marrowfield")));

        when(villages.setName(VillagerVillageService.HOLDER, "east", Optional.of("Marrowfield")))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "village_name_store_failed", "Not stored."));
        assertEquals(Optional.empty(), names.store("east", "Marrowfield"));
    }

    @Test
    void anUnknownResidentARefusedReadOrALostProviderAnswersNothing() {
        when(villages.description("north"))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete", "Not yet."));
        assertTrue(names.describe(actor).isEmpty());
        when(residents.byActor(new ActorId(actor))).thenReturn(Optional.empty());
        assertTrue(names.describe(actor).isEmpty());
        when(villages.name("east")).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "None."));
        assertTrue(names.store("east", "Marrowfield").isEmpty());

        serverThread = false;
        assertTrue(names.describe(actor).isEmpty());
        assertTrue(names.store("north", "Pinewatch").isEmpty());
        serverThread = true;
        available = false;
        assertTrue(names.describe(actor).isEmpty());
        assertTrue(names.store("north", "Pinewatch").isEmpty());
        verify(villages, never()).setName(any(), any(), any());
    }

    @Test
    void aVillagesNameAndNeighbourAreReadForItsPlacesAndTheNameAloneWhenItCannotBeDescribed() {
        when(villages.description("south")).thenReturn(ApiResult.success(description(Optional.of("Dry Creek"))));
        assertEquals(new VillagerVillageNames.Neighbourhood(Optional.of("Dry Creek"),
                Optional.of(new VillagePlacesPort.Neighbour(Optional.of("Dry Creek"), 412, "south-east"))),
                VillagerVillageNames.neighbourhood(api, "south"));

        when(villages.description("south"))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "Nobody is observed there."));
        assertEquals(new VillagerVillageNames.Neighbourhood(Optional.of("Dry Creek"), Optional.empty()),
                VillagerVillageNames.neighbourhood(api, "south"));

        when(villages.name("south")).thenThrow(new IllegalStateException("private"));
        assertEquals(VillagerVillageNames.Neighbourhood.UNKNOWN, VillagerVillageNames.neighbourhood(api, "south"));
    }

    @Test
    void everyVillageIsGivenWithItsNameOrNoneIs() {
        assertEquals(Optional.of(Map.of("north", Optional.empty(), "south", Optional.of("Dry Creek"), "east", Optional.empty())),
                names.names());

        when(villages.name("east")).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "village_names_unread", "Not now."));
        assertTrue(names.names().isEmpty(), "east is not passed off as nameless");
        assertTrue(names.describe(actor).isEmpty(), "and no name is written while one may be taken unseen");
        when(villages.name("east")).thenThrow(new IllegalStateException("private"));
        assertTrue(names.names().isEmpty());
        when(residents.residents()).thenReturn(List.of());
        assertEquals(Optional.of(Map.of()), names.names(), "no village at all is an answer");
        serverThread = false;
        assertTrue(names.names().isEmpty());
        serverThread = true;
        available = false;
        assertTrue(names.names().isEmpty());
    }

    @Test
    void anOperatorsVillageIsTheOneWhoseExtentHoldsTheSpotAndItsNameIsSetOrClearedOutright() {
        UUID world = UUID.randomUUID();
        when(residents.village("north")).thenReturn(ApiResult.success(new VillagerVillageSnapshot("north",
                new WorldPosition(world, "minecraft:overworld", 100, 70, 100, 0f, 0f), 48, 24, false, List.of(),
                Optional.empty(), 1L, Optional.empty())));
        when(residents.village("south")).thenReturn(ApiResult.success(new VillagerVillageSnapshot("south",
                new WorldPosition(world, "minecraft:overworld", 100, 70, 600, 0f, 0f), 48, 24, false, List.of(),
                Optional.empty(), 1L, Optional.of("Dry Creek"))));
        when(residents.village("east"))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "Nobody is observed there."));

        assertEquals(Optional.of(new VillageNamePort.Standing("south", Optional.of("Dry Creek"), List.of())),
                names.villageAt(world, 110, 72, 590));
        assertEquals(Optional.of(new VillageNamePort.Standing("north", Optional.empty(), List.of("Dry Creek"))),
                names.villageAt(world, 100, 70, 100));
        assertTrue(names.villageAt(world, 100, 70, 300).isEmpty(), "between two villages is no village");
        assertTrue(names.villageAt(UUID.randomUUID(), 100, 70, 100).isEmpty(), "nor is the same spot in another world");

        when(villages.setName(VillagerVillageService.HOLDER, "south", Optional.empty()))
                .thenReturn(ApiResult.success(Optional.empty()));
        when(villages.setName(VillagerVillageService.HOLDER, "south", Optional.of("Marrowfield")))
                .thenReturn(ApiResult.success(Optional.of("Marrowfield")));
        when(villages.setName(VillagerVillageService.HOLDER, "north", Optional.of("Pinewatch")))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "village_name_store_failed", "Not stored."));
        assertTrue(names.rename("south", Optional.empty()));
        assertTrue(names.rename("south", Optional.of("Marrowfield")), "a named village's name is replaced in one step");
        assertEquals(false, names.rename("north", Optional.of("Pinewatch")));
        serverThread = false;
        assertEquals(false, names.rename("south", Optional.empty()));
        assertTrue(names.villageAt(world, 100, 70, 100).isEmpty());
    }

    private static VillagerResidentProfile profile(String villageKey) {
        VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
        when(profile.villageKey()).thenReturn(villageKey);
        return profile;
    }

    /** A taiga village of nine with fields, a quarry and a meeting well, and a neighbour to the south-east. */
    private static VillagerVillageDescription description(Optional<String> name) {
        Map<String, Integer> professions = new LinkedHashMap<>();
        professions.put("farmer", 3);
        professions.put("guard", 2);
        return new VillagerVillageDescription("north", name, "minecraft:taiga", "taiga", 23, 52.0, 9, professions,
                Optional.of(6), Optional.of(31), 1, true, 4, Map.of("minecraft:composter", 3), 48, true,
                Optional.empty(), List.of("baker"), List.of("minecraft:bucket"),
                Optional.of(new VillagerVillageDescription.Neighbour("south", Optional.of("Dry Creek"), 411.6, "south-east")),
                Optional.empty());
    }
}
