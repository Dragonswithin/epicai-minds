package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.runtime.ingest.VillageReplayPort;
import ai.epic.villagers.api.*;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Public immutable historical facts only. Current residents/services, player accounts and models are never consulted. */
final class VillagerVillageHistoryTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerEventService events = mock(VillagerEventService.class);
    private final UUID source = UUID.randomUUID(), world = UUID.randomUUID();
    private final String village = world + ":0:0";
    private final VillagerEventWitness member = new VillagerEventWitness(new ActorId(UUID.randomUUID()), UUID.randomUUID());
    private boolean main = true, available = true;
    private final VillagerVillageHistory reader = new VillagerVillageHistory(api, () -> main, () -> available);

    @BeforeEach void setup() { when(api.events()).thenReturn(events); }
    private VillagerVillageEvent alarm(Optional<List<VillagerEventWitness>> members) {
        return new VillagerVillageEvent(1, source, UUID.randomUUID(), world, VillagerVillageEventKind.ALARM_RAISED,
                village, true, Optional.empty(), 12, Instant.EPOCH, Optional.empty(), Optional.empty(), Optional.empty(),
                members, Optional.empty());
    }
    private void page(VillagerVillageEvent event) {
        when(events.replayVillages(any(), anyInt())).thenReturn(ApiResult.success(new VillagerVillageReplay(source, List.of(event),
                event.cursor(), 1, 1, Set.of(VillagerVillageReplay.Gap.PRIOR_HISTORY_UNKNOWN))));
    }

    @Test void exactAtEventPairsAndStableIdsReachHistoryWithoutCurrentRoster() {
        var event = alarm(Optional.of(List.of(member))); page(event);
        var result = reader.replay(Optional.empty(), 16).orElseThrow();
        var fact = result.events().getFirst();
        assertEquals(event.eventId(), fact.eventId()); assertEquals(world, fact.worldId());
        assertEquals(member.characterId(), fact.memory().orElseThrow().witnesses().getFirst().characterId());
        assertEquals(member.actorId().value(), fact.memory().orElseThrow().witnesses().getFirst().actorId());
        assertEquals(Set.of(VillageReplayPort.Gap.PRIOR_HISTORY_UNKNOWN), result.gaps());
        verify(api).events(); verifyNoMoreInteractions(api);
    }

    @Test void unknownMembersAreNotCertifiedEmptyWhileActualEmptyRemainsEmpty() {
        page(alarm(Optional.empty()));
        var unknown = reader.replay(Optional.empty(), 16).orElseThrow().events().getFirst();
        assertFalse(unknown.projectionKnown()); assertTrue(unknown.memory().isEmpty());
        page(alarm(Optional.of(List.of())));
        var empty = reader.replay(Optional.empty(), 16).orElseThrow().events().getFirst();
        assertTrue(empty.projectionKnown()); assertTrue(empty.memory().orElseThrow().witnesses().isEmpty());
    }

    @Test void killUnknownProfileIsRetainedButNotReplacedWithTodaysActorOccupant() {
        UUID killerId = UUID.randomUUID();
        var kill = new VillagerKill(killerId, "minecraft:zombie", world, 1, 64, 2);
        var event = kill(kill, Optional.empty()); page(event);
        var unknown = reader.replay(Optional.empty(), 16).orElseThrow().events().getFirst();
        assertFalse(unknown.projectionKnown()); assertTrue(unknown.details().contains(killerId.toString()));
        var killer = mock(VillagerResidentProfile.class);
        when(killer.identityId()).thenReturn(killerId); when(killer.villageKey()).thenReturn(village);
        when(killer.identityName()).thenReturn("Historical Ada"); when(killer.actorId()).thenReturn(member.actorId());
        when(killer.scheduleKind()).thenReturn(VillagerScheduleKind.STANDARD);
        when(killer.ownerKey()).thenReturn(new ai.epic.core.api.actor.OwnerKey("epicai-villagers", "historic-slot"));
        page(kill(kill, Optional.of(killer)));
        var known = reader.replay(Optional.empty(), 16).orElseThrow().events().getFirst();
        assertEquals(Optional.of("Historical Ada"), known.memory().orElseThrow().subjectName());
        assertEquals(Optional.of(killerId), known.memory().orElseThrow().subject());
        verify(api, never()).residents();
    }

    @Test void featureAndNamingAreRetainedExactWithoutInventingNewMemories() {
        var place = new VillagerVillagePlace(VillagerVillageFeatureKind.STORAGE,
                new WorldPosition(world, "minecraft:overworld", 1, 65, 2, 0, 0), "a barrel", Optional.empty());
        var event = new VillagerVillageEvent(1, source, UUID.randomUUID(), world, VillagerVillageEventKind.FEATURE_ADDED,
                village, false, Optional.of(place), 15, Instant.ofEpochSecond(3, 4), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(List.of(member)), Optional.empty());
        page(event);
        var fact = reader.replay(Optional.empty(), 16).orElseThrow().events().getFirst();
        assertTrue(fact.projectionKnown()); assertTrue(fact.memory().isEmpty());
        var details = JsonParser.parseString(fact.details()).getAsJsonObject().getAsJsonObject("place");
        assertEquals("a barrel", details.get("label").getAsString());
        assertEquals(65, details.get("y").getAsInt()); assertEquals(world.toString(), details.get("world").getAsString());
    }

    @Test void unavailableOffThreadAndForeignPageCannotAuthorizeCursorOrHistory() {
        page(alarm(Optional.of(List.of(member)))); main = false;
        assertTrue(reader.replay(Optional.empty(), 16).isEmpty()); verifyNoInteractions(events);
        main = true; available = false; assertTrue(reader.replay(Optional.empty(), 16).isEmpty());
        available = true;
        when(events.replayVillages(any(), anyInt())).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "uncertain", "unconfirmed"));
        assertTrue(reader.replay(Optional.of(new IngestionCursor(source, 0)), 16).isEmpty());
    }

    private VillagerVillageEvent kill(VillagerKill kill, Optional<VillagerResidentProfile> profile) {
        return new VillagerVillageEvent(1, source, UUID.randomUUID(), world, VillagerVillageEventKind.HOSTILE_KILLED,
                village, false, Optional.empty(), 14, Instant.EPOCH, Optional.empty(), Optional.empty(), Optional.of(kill),
                Optional.of(List.of(member)), profile);
    }
}
