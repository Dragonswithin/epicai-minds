package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.api.VillagerVillageSnapshot;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that {@link VillagerVillagePlaces} answers only for the village a resident's own
 * profile names, keeps Villagers' labels and owners, adds a village's name and neighbour where
 * Villagers can say them, and answers nothing when it cannot read.
 * Villagers' API is mocked; its survey and its definition of a village are not exercised.
 */
final class VillagerVillagePlacesTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerResidentService residents = mock(VillagerResidentService.class);
    private final VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
    private final UUID world = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerVillagePlaces places = new VillagerVillagePlaces(api, () -> serverThread, () -> available);

    @BeforeEach
    void aResidentOfOneVillage() {
        when(api.residents()).thenReturn(residents);
        when(residents.byActor(new ActorId(actor))).thenReturn(Optional.of(profile));
        when(profile.villageKey()).thenReturn("village-a");
        when(residents.village("village-a")).thenReturn(ApiResult.success(new VillagerVillageSnapshot("village-a",
                at(world, 10, 70, -5), 48, 24, true, List.of(
                new VillagerVillagePlace(VillagerVillageFeatureKind.MEETING_WELL, at(world, 12, 70, -6), "the village bell",
                        Optional.empty()),
                new VillagerVillagePlace(VillagerVillageFeatureKind.HOMESTEAD, at(world, 20, 71, 3), "Ada's home",
                        Optional.of(owner)),
                new VillagerVillagePlace(VillagerVillageFeatureKind.STORAGE, at(UUID.randomUUID(), 0, 0, 0), "a barrel",
                        Optional.empty())),
                Optional.empty(), 123L)));
    }

    @Test
    void theResidentsOwnVillageKeepsItsExtentAlarmLabelsAndOwners() {
        VillagePlacesPort.Village village = places.villageOf(actor).orElseThrow();

        assertEquals(new VillagePlacesPort.Village(world, 10, 70, -5, 48, 24, true, List.of(
                new VillagePlacesPort.Place("the village bell", 12, 70, -6, Optional.empty()),
                new VillagePlacesPort.Place("Ada's home", 20, 71, 3, Optional.of(owner)))), village,
                "a place in another world is left out");
        assertTrue(village.contains(world, 10, 70, -5));
    }

    @Test
    void theVillagesNameIsAddedEvenWhenItCannotBeDescribedNow() {
        VillagerVillageService villages = mock(VillagerVillageService.class);
        when(api.villages()).thenReturn(villages);
        when(villages.description("village-a"))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete", "Not yet."));
        when(villages.name("village-a")).thenReturn(ApiResult.success(Optional.of("Pinewatch")));

        VillagePlacesPort.Village named = places.villageOf(actor).orElseThrow();
        assertEquals(Optional.of("Pinewatch"), named.name());
        assertEquals(Optional.empty(), named.nearest(), "a village that cannot be described keeps its places and its name");
        assertEquals(2, named.places().size());
    }

    @Test
    void anUnknownResidentARefusedReadOrALostProviderAnswersNothing() {
        when(residents.village("village-a"))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "No village."));
        assertTrue(places.villageOf(actor).isEmpty());
        when(residents.byActor(new ActorId(actor))).thenReturn(Optional.empty());
        assertTrue(places.villageOf(actor).isEmpty());

        serverThread = false;
        assertTrue(places.villageOf(actor).isEmpty());
        serverThread = true;
        available = false;
        assertTrue(places.villageOf(actor).isEmpty());
        verify(residents, never()).village("village-b");
    }

    private static WorldPosition at(UUID world, double x, double y, double z) {
        return new WorldPosition(world, "minecraft:overworld", x, y, z, 0f, 0f);
    }
}
