package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.dialogue.ResidentRelations.Pastime;
import ai.epic.minds.runtime.dialogue.ResidentRelationsPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerRelationsService;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerResidentService;
import ai.epic.villagers.api.VillagerStanding;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that {@link VillagerRelationsSync} reads the roster's character ids, stores a
 * resident's friends, pastimes and standing as Villagers' relations under this plugin's holder, returns
 * Villagers' refusal code as it is, and fails closed off the server thread or once Villagers is
 * gone. Villagers' API is mocked; what Villagers does with relations is not exercised.
 */
final class VillagerRelationsSyncTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerRelationsService relations = mock(VillagerRelationsService.class);
    private boolean serverThread = true;
    private boolean available = true;
    private final VillagerRelationsSync sync = new VillagerRelationsSync(api, () -> serverThread, () -> available);

    @Test
    void friendsAndPastimesAreStoredUnderThisPluginsHolderAndARefusalIsItsCode() {
        UUID character = UUID.randomUUID();
        UUID friend = UUID.randomUUID();
        VillagerResidentService residents = mock(VillagerResidentService.class);
        VillagerResidentProfile profile = mock(VillagerResidentProfile.class);
        when(profile.identityId()).thenReturn(character);
        when(api.residents()).thenReturn(residents);
        when(residents.residents()).thenReturn(List.of(profile));
        when(api.relations()).thenReturn(relations);
        UUID player = UUID.randomUUID();
        UUID rival = UUID.randomUUID();
        VillagerRelations wanted = VillagerRelations.of(List.of(friend),
                List.of(VillagerPastime.FISHING, VillagerPastime.WALKING_OUT),
                new VillagerStanding(Set.of(friend), Set.of(rival), Set.of(), Set.of(player)));
        when(relations.set(VillagerRelationsService.HOLDER, character, wanted)).thenReturn(ApiResult.success(wanted));

        assertEquals(List.of(character), sync.residents());
        assertEquals(ResidentRelationsPort.SET, sync.hand(character, List.of(friend),
                List.of(Pastime.FISHING, Pastime.WALKING_OUT),
                new ResidentRelationsPort.Standing(List.of(friend), List.of(rival), List.of(), List.of(player)), Optional.empty()));

        when(relations.set(any(), any(), any())).thenReturn(ApiResult.failure(ApiOutcome.INVALID, "friend_not_found",
                "No such resident."));
        UUID stranger = UUID.randomUUID();
        assertEquals("friend_not_found", sync.hand(character, List.of(stranger), List.of(Pastime.GARDENING),
                new ResidentRelationsPort.Standing(List.of(stranger), List.of(), List.of(), List.of()), Optional.empty()));
        assertEquals("invalid", sync.hand(character, List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()), List.of(Pastime.GARDENING), ResidentRelationsPort.Standing.NONE, Optional.empty()));
    }

    @Test
    void withdrawingCompletenessPreservesAllUnrelatedOwnerValues() {
        UUID character = UUID.randomUUID(), friend = UUID.randomUUID(), player = UUID.randomUUID();
        var stored = VillagerRelations.of(List.of(friend), List.of(VillagerPastime.GARDENING),
                new VillagerStanding(Set.of(), Set.of(), Set.of(player), Set.of()))
                .withMetPlayers(Optional.of(Set.of()));
        when(api.relations()).thenReturn(relations);
        when(relations.get(character)).thenReturn(ApiResult.success(stored));
        var unknown = stored.withMetPlayers(Optional.empty());
        when(relations.set(VillagerRelationsService.HOLDER, character, unknown))
                .thenReturn(ApiResult.success(unknown));
        assertEquals(ResidentRelationsPort.SET, sync.unknownMeetings(character));
        verify(relations).set(VillagerRelationsService.HOLDER, character, unknown);
        when(relations.get(character)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unavailable", "Unknown"));
        assertEquals("relations_unreadable", sync.unknownMeetings(character));
        verify(relations, org.mockito.Mockito.times(1)).set(any(), any(), any());
    }

    @Test
    void actualIncarnationTimestampAndCompleteSetAreNotInferredFromNames() {
        UUID character = UUID.randomUUID(), player = UUID.randomUUID();
        var residents = mock(VillagerResidentService.class);
        var profile = mock(VillagerResidentProfile.class);
        when(api.residents()).thenReturn(residents);
        when(residents.byIdentity(character)).thenReturn(Optional.of(profile));
        when(profile.createdAtMillis()).thenReturn(123456L);
        assertEquals(Optional.of(java.time.Instant.ofEpochMilli(123456)), sync.createdAt(character));
        when(api.relations()).thenReturn(relations);
        var expected = VillagerRelations.of(List.of(), List.of(VillagerPastime.GARDENING), VillagerStanding.NONE)
                .withMetPlayers(Optional.of(Set.of(player)));
        when(relations.set(VillagerRelationsService.HOLDER, character, expected))
                .thenReturn(ApiResult.success(expected));
        assertEquals(ResidentRelationsPort.SET, sync.hand(character, List.of(), List.of(Pastime.GARDENING),
                ResidentRelationsPort.Standing.NONE, Optional.of(Set.of(player))));
        verify(relations).set(VillagerRelationsService.HOLDER, character, expected);
    }

    @Test
    void offTheServerThreadOrWithVillagersGoneNothingIsReadOrWritten() {
        serverThread = false;
        assertEquals(List.of(), sync.residents());
        assertEquals("villagers_unavailable", sync.hand(UUID.randomUUID(), List.of(), List.of(Pastime.FISHING),
                ResidentRelationsPort.Standing.NONE, Optional.empty()));
        serverThread = true;
        available = false;
        assertEquals("villagers_unavailable", sync.hand(UUID.randomUUID(), List.of(), List.of(Pastime.FISHING),
                ResidentRelationsPort.Standing.NONE, Optional.empty()));
        verify(api, never()).relations();
    }
}
