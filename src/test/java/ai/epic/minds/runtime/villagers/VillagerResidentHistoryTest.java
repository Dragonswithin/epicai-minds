package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.runtime.ingest.ResidentReplayPort;
import ai.epic.minds.runtime.ingest.VillageLifePort;
import ai.epic.villagers.api.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class VillagerResidentHistoryTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerEventService events = mock(VillagerEventService.class);
    private final UUID source = UUID.randomUUID(), world = UUID.randomUUID();
    private final VillagerResidentProfile dead = profile("Ada"), successor = profile("Iris");
    private final VillagerEventWitness retained = new VillagerEventWitness(new ActorId(UUID.randomUUID()), UUID.randomUUID());
    private boolean main = true, available = true;
    private final VillagerResidentHistory reader = new VillagerResidentHistory(api, () -> main, () -> available);

    @BeforeEach void setup() { when(api.events()).thenReturn(events); }

    private VillagerResidentEvent event(long sequence, VillagerResidentEventKind kind,
                                        Optional<List<VillagerEventWitness>> members) {
        var who = kind == VillagerResidentEventKind.REPLACED ? successor : dead;
        return new VillagerResidentEvent(sequence, source, new UUID(1, sequence), world, kind, who,
                kind == VillagerResidentEventKind.REPLACED ? Optional.of(dead) : Optional.empty(),
                kind == VillagerResidentEventKind.DIED ? Optional.of("lava") : Optional.empty(), 5, Instant.EPOCH, members);
    }

    private void page(List<VillagerResidentEvent> records, Set<VillagerResidentReplay.Gap> gaps) {
        long head = records.getLast().sequence();
        when(events.replay(any(), anyInt())).thenReturn(ApiResult.success(new VillagerResidentReplay(source, records,
                new VillagerEventCursor(source, head), 1, head, gaps)));
    }

    @Test
    void retainedActorCharacterPairsReplaceHistoricalInferenceFromCurrentRoster() {
        var self = new VillagerEventWitness(dead.actorId(), dead.identityId());
        var newborn = new VillagerEventWitness(successor.actorId(), successor.identityId());
        page(List.of(event(1, VillagerResidentEventKind.DIED, Optional.of(List.of(retained, self))),
                event(2, VillagerResidentEventKind.REPLACED, Optional.of(List.of(retained, newborn)))), Set.of());
        var read = reader.replay(Optional.empty(), 16).orElseThrow();
        var died = read.entries().getFirst().memory().orElseThrow();
        assertEquals(List.of(new VillageLifePort.Witness(retained.actorId().value(), retained.characterId())), died.witnesses());
        assertEquals("resident/" + source + "/" + new UUID(1, 1), died.id());
        assertEquals(Optional.of("Ada"), died.subjectName());
        assertEquals(Optional.of("lava"), died.cause());
        assertEquals(world, read.entries().getFirst().worldId());
        var replaced = read.entries().getLast().memory().orElseThrow();
        assertEquals(Optional.of("Ada"), replaced.predecessorName());
        assertTrue(replaced.witnesses().stream().anyMatch(witness -> witness.characterId().equals(successor.identityId())));
        verify(api, never()).residents();
    }

    @Test
    void unknownMembersAreNotAnEmptyKnownSetAndIgnoredKindsDoNotFabricateMemories() {
        page(List.of(event(1, VillagerResidentEventKind.DIED, Optional.empty()),
                event(2, VillagerResidentEventKind.RECORDED, Optional.empty())), Set.of());
        var entries = reader.replay(Optional.empty(), 16).orElseThrow().entries();
        assertFalse(entries.getFirst().knownMembers());
        assertTrue(entries.getFirst().memory().isEmpty());
        assertTrue(entries.getLast().knownMembers());
        assertTrue(entries.getLast().memory().isEmpty());
        verify(api, never()).residents();
    }

    @Test
    void currentUnavailableOrForeignSourcesCannotBecomeAnEmptySuccessfulHistory() {
        when(events.replay(any(), anyInt())).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE,
                "resident_history_unavailable", "private diagnostic"));
        assertTrue(reader.replay(Optional.empty(), 16).isEmpty());
        var foreign = new VillagerResidentEvent(1, UUID.randomUUID(), UUID.randomUUID(), world,
                VillagerResidentEventKind.DIED, dead, Optional.empty(), Optional.empty(), 5, Instant.EPOCH,
                Optional.of(List.of(retained)));
        page(List.of(foreign), Set.of());
        assertTrue(reader.replay(Optional.empty(), 16).isEmpty());
    }

    @Test
    void exactCursorAndGapProjectionArePreservedWithoutProviderCallsOffThread() {
        page(List.of(event(2, VillagerResidentEventKind.STARVING, Optional.of(List.of(retained)))),
                Set.of(VillagerResidentReplay.Gap.PRIOR_HISTORY_UNKNOWN));
        var after = Optional.of(new IngestionCursor(source, 1));
        var read = reader.replay(after, 16).orElseThrow();
        assertEquals(Set.of(ResidentReplayPort.Gap.PRIOR_HISTORY_UNKNOWN), read.gaps());
        verify(events).replay(Optional.of(new VillagerEventCursor(source, 1)), 16);
        clearInvocations(api, events);
        main = false; assertTrue(reader.replay(after, 16).isEmpty());
        main = true; available = false; assertTrue(reader.replay(after, 16).isEmpty());
        verifyNoInteractions(api, events);
    }

    private static VillagerResidentProfile profile(String name) {
        var profile = mock(VillagerResidentProfile.class);
        when(profile.identityId()).thenReturn(UUID.randomUUID());
        when(profile.identityName()).thenReturn(name);
        when(profile.actorId()).thenReturn(new ActorId(UUID.randomUUID()));
        when(profile.villageKey()).thenReturn("village");
        return profile;
    }
}
