package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.dialogue.ResidentTravelPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerVillageService;
import ai.epic.villagers.api.VillagerVisit;
import ai.epic.villagers.api.VillagerVisitId;
import ai.epic.villagers.api.VillagerVisitState;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that {@link VillagerTraderVisits} tells a trip only while it is under way, names
 * villages by the names Villagers keeps and never by their keys, lists a village's visitors
 * without the asker itself, and answers nothing when it cannot read. Villagers' API is mocked;
 * when a trader goes and what it trades are not exercised.
 */
final class VillagerTraderVisitsTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerResidentService residents = mock(VillagerResidentService.class);
    private final VillagerVillageService villages = mock(VillagerVillageService.class);
    private final UUID traderActor = UUID.randomUUID();
    private final UUID traderIdentity = UUID.randomUUID();
    private final UUID hostActor = UUID.randomUUID();
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerTraderVisits visits = new VillagerTraderVisits(api, () -> serverThread, () -> available);

    @BeforeEach
    void aTraderOfTheNorthVillageAndAHostOfTheSouth() {
        VillagerResidentProfile trader = profile(traderIdentity, "Tom", "Merchant", "north");
        VillagerResidentProfile host = profile(UUID.randomUUID(), "Ilse", "Farmer", "south");
        when(api.residents()).thenReturn(residents);
        when(api.villages()).thenReturn(villages);
        when(residents.byActor(new ActorId(traderActor))).thenReturn(Optional.of(trader));
        when(residents.byActor(new ActorId(hostActor))).thenReturn(Optional.of(host));
        when(residents.byIdentity(traderIdentity)).thenReturn(Optional.of(trader));
        when(villages.name("north")).thenReturn(ApiResult.success(Optional.of("Pinehollow")));
        when(villages.name("south")).thenReturn(ApiResult.success(Optional.empty()));
        when(villages.visit(traderIdentity)).thenReturn(ApiResult.success(visit(VillagerVisitState.VISITING)));
        when(villages.visitors("south")).thenReturn(ApiResult.success(List.of(visit(VillagerVisitState.VISITING))));
        when(villages.visitors("north")).thenReturn(ApiResult.success(List.of()));
    }

    @Test
    void aTripUnderWayIsToldWithItsVillagesByNameAndItsGoodsInPlainWords() {
        assertEquals(Optional.of(new ResidentTravelPort.Trip(ResidentTravelPort.Stage.VISITING, Optional.of("Pinehollow"),
                Optional.empty(), List.of("64 oak log"), List.of("bucket"))), visits.tripOf(traderActor),
                "a village without a name is left unnamed, never told by its key");

        when(villages.visit(traderIdentity)).thenReturn(ApiResult.success(visit(VillagerVisitState.HOME)));
        assertTrue(visits.tripOf(traderActor).isEmpty(), "a trip that has ended is no trip");
        when(villages.visit(traderIdentity))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "visit_not_found", "No trip."));
        assertTrue(visits.tripOf(traderActor).isEmpty());
    }

    @Test
    void aVillagesVisitorsAreToldToItsOwnPeopleAndATraderIsNoVisitorToItself() {
        assertEquals(List.of(new ResidentTravelPort.Visitor("Tom", "Merchant", Optional.of("Pinehollow"),
                List.of("64 oak log"))), visits.visitorsWith(hostActor), "with what he brought to sell");
        assertTrue(visits.visitorsWith(traderActor).isEmpty(), "nobody is visiting the trader's own village");

        when(villages.visitors("north")).thenReturn(ApiResult.success(List.of(visit(VillagerVisitState.VISITING))));
        assertTrue(visits.visitorsWith(traderActor).isEmpty(), "and it is never listed to itself");
    }

    @Test
    void anUnknownResidentARefusedReadOrALostProviderAnswersNothing() {
        when(villages.visitors("south"))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "Not yet."));
        assertTrue(visits.visitorsWith(hostActor).isEmpty());
        assertTrue(visits.tripOf(UUID.randomUUID()).isEmpty());
        when(villages.visit(traderIdentity)).thenThrow(new IllegalStateException("private"));
        assertTrue(visits.tripOf(traderActor).isEmpty());

        serverThread = false;
        assertTrue(visits.tripOf(traderActor).isEmpty());
        serverThread = true;
        available = false;
        assertTrue(visits.visitorsWith(hostActor).isEmpty());
    }

    private VillagerVisit visit(VillagerVisitState state) {
        boolean ended = state == VillagerVisitState.HOME;
        return new VillagerVisit(new VillagerVisitId(UUID.randomUUID()),
                new VillagerEncounterParty(new ActorId(traderActor), traderIdentity), "north", "south", state,
                List.of(new ExchangeLine(new ItemKey("minecraft:oak_log"), 64)), List.of(new ItemKey("minecraft:bucket")),
                100L, Optional.of(4_600L), ended ? Optional.of(9_000L) : Optional.empty(),
                ended ? Optional.of("returned") : Optional.empty());
    }

    private static VillagerResidentProfile profile(UUID identity, String name, String trade, String village) {
        VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
        when(profile.identityId()).thenReturn(identity);
        when(profile.identityName()).thenReturn(name);
        when(profile.professionDisplayName()).thenReturn(trade);
        when(profile.villageKey()).thenReturn(village);
        return profile;
    }
}
