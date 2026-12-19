package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.minds.runtime.dialogue.PersonaTraits;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that {@link VillagerDispositionSync} gives Villagers each resident's nature once,
 * adds what is missing to a set it made earlier without touching what that set holds, leaves a
 * complete set and another holder's set alone, bounds a pass and fails closed.
 * Villagers' API is mocked; what Villagers does with the values is not exercised.
 */
final class VillagerDispositionSyncTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerResidentService residents = mock(VillagerResidentService.class);
    private final VillagerDispositionService dispositions = mock(VillagerDispositionService.class);
    private final List<VillagerResidentProfile> roster = new ArrayList<>();
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerDispositionSync sync = new VillagerDispositionSync(api, () -> serverThread, () -> available);

    @BeforeEach
    void villagersStoresWhatItIsGiven() {
        when(api.residents()).thenReturn(residents);
        when(api.dispositions()).thenReturn(dispositions);
        when(residents.residents()).thenReturn(roster);
        when(dispositions.set(any(), any(), any())).thenAnswer(call -> ApiResult.success(new VillagerDispositions(
                call.getArgument(1), call.getArgument(2), Optional.of(call.<PluginKey>getArgument(0)))));
    }

    @Test
    void aResidentWithNoDispositionsGetsItsOwnNatureAndASettledOneIsLeftAlone() {
        UUID fresh = resident(Optional.empty());
        UUID settled = resident(Optional.of(VillagerDispositionService.HOLDER), Map.of(
                VillagerDisposition.GENEROSITY, 0.9, VillagerDisposition.SOCIABILITY, 0.1,
                VillagerDisposition.SHREWDNESS, 0.3, VillagerDisposition.COURAGE, 0.7,
                VillagerDisposition.DILIGENCE, 0.8, VillagerDisposition.TRUST, 0.4));
        UUID anothers = resident(Optional.of(new PluginKey("some-other-plugin")));

        assertEquals(1, sync.sync());

        PersonaTraits traits = PersonaTraits.of(fresh);
        verify(dispositions).set(VillagerDispositionService.HOLDER, fresh, Map.of(
                VillagerDisposition.GENEROSITY, traits.generosity().value(),
                VillagerDisposition.SOCIABILITY, traits.sociability().value(),
                VillagerDisposition.SHREWDNESS, traits.level(PersonaTraits.Trait.SHREWDNESS).value(),
                VillagerDisposition.COURAGE, traits.level(PersonaTraits.Trait.COURAGE).value(),
                VillagerDisposition.DILIGENCE, traits.level(PersonaTraits.Trait.DILIGENCE).value(),
                VillagerDisposition.TRUST, traits.level(PersonaTraits.Trait.TRUST).value()));
        verify(dispositions, never()).set(any(), org.mockito.ArgumentMatchers.eq(settled), any());
        verify(dispositions, never()).set(any(), org.mockito.ArgumentMatchers.eq(anothers), any());
    }

    @Test
    void aSetMadeBeforeShrewdnessWasHandedOverGetsItAddedAndKeepsWhatItHolds() {
        // 0.9 and 0.2 are not what this character's nature gives: what Villagers holds is kept, not redrawn.
        UUID earlier = resident(Optional.of(VillagerDispositionService.HOLDER), Map.of(
                VillagerDisposition.GENEROSITY, 0.9, VillagerDisposition.SOCIABILITY, 0.2));

        assertEquals(1, sync.sync());

        verify(dispositions).set(VillagerDispositionService.HOLDER, earlier, Map.of(
                VillagerDisposition.GENEROSITY, 0.9, VillagerDisposition.SOCIABILITY, 0.2,
                VillagerDisposition.SHREWDNESS, PersonaTraits.of(earlier).level(PersonaTraits.Trait.SHREWDNESS).value(),
                VillagerDisposition.COURAGE, PersonaTraits.of(earlier).level(PersonaTraits.Trait.COURAGE).value(),
                VillagerDisposition.DILIGENCE, PersonaTraits.of(earlier).level(PersonaTraits.Trait.DILIGENCE).value(),
                VillagerDisposition.TRUST, PersonaTraits.of(earlier).level(PersonaTraits.Trait.TRUST).value()));
        assertEquals(List.of(VillagerDisposition.GENEROSITY, VillagerDisposition.SOCIABILITY,
                VillagerDisposition.SHREWDNESS, VillagerDisposition.COURAGE,
                VillagerDisposition.DILIGENCE, VillagerDisposition.TRUST), VillagerDispositionSync.GIVEN);
        for (VillagerDisposition given : VillagerDispositionSync.GIVEN) {
            PersonaTraits.Trait.valueOf(given.name()); // each is handed over from the trait of the same name
        }
    }

    @Test
    void onePassWritesABoundedNumberAndSkipsWhatVillagersRefuses() {
        for (int index = 0; index < VillagerDispositionSync.MAX_WRITES + 5; index++) {
            resident(Optional.empty());
        }
        assertEquals(VillagerDispositionSync.MAX_WRITES, sync.sync());
        verify(dispositions, times(VillagerDispositionSync.MAX_WRITES)).set(any(), any(), any());

        // doReturn: re-stubbing with when() would run the earlier answer against null arguments.
        doReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "disposition_store_failed", "Store failed."))
                .when(dispositions).set(any(), any(), any());
        assertEquals(0, sync.sync());
        UUID unknown = resident(Optional.empty());
        when(dispositions.get(unknown))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "No resident."));
        assertEquals(0, sync.sync());
    }

    @Test
    void offTheServerThreadOrWithoutVillagersNothingIsRead() {
        resident(Optional.empty());
        serverThread = false;
        assertEquals(0, sync.sync());
        serverThread = true;
        available = false;
        assertEquals(0, sync.sync());
        verifyNoInteractions(dispositions, residents);

        available = true;
        when(api.dispositions()).thenThrow(new IllegalStateException("private"));
        assertEquals(0, sync.sync());
    }

    private UUID resident(Optional<PluginKey> setBy) {
        return resident(setBy, setBy.isPresent() ? Map.of(VillagerDisposition.GENEROSITY, 0.9) : Map.of());
    }

    private UUID resident(Optional<PluginKey> setBy, Map<VillagerDisposition, Double> held) {
        UUID identity = UUID.randomUUID();
        VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
        when(profile.identityId()).thenReturn(identity);
        roster.add(profile);
        when(dispositions.get(identity)).thenReturn(ApiResult.success(new VillagerDispositions(identity, held, setBy)));
        return identity;
    }
}
