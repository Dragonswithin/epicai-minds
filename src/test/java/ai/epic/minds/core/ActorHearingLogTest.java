package ai.epic.minds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.perception.HeardSound;
import ai.epic.core.api.perception.PerceptionService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that the hearing log keeps Core listening near players and keeps notable sounds.
 *
 * <p>Core's actor and perception services are mocked; no Paper server or Core runtime runs.
 */
final class ActorHearingLogTest {
    private final EpicAiCoreApi api = mock(EpicAiCoreApi.class);
    private final ActorService actors = mock(ActorService.class);
    private final PerceptionService perception = mock(PerceptionService.class);
    private final AtomicLong tick = new AtomicLong(1_000);
    private final WorldPosition player = new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 0, 64, 0, 0, 0);
    private final List<WorldPosition> players = new ArrayList<>(List.of(player));
    private final ActorId actor = ActorId.random();
    private final UUID walker = UUID.randomUUID();
    private ActorHearingLog log;

    @BeforeEach
    void actorNearOnePlayer() {
        when(api.actors()).thenReturn(actors);
        when(api.perception()).thenReturn(perception);
        ActorSummary summary = mock(ActorSummary.class);
        when(summary.actorId()).thenReturn(actor);
        when(actors.near(player, 24.0, 32)).thenReturn(ApiResult.success(List.of(summary)));
        when(perception.heard(eq(actor), anyLong(), anyInt())).thenReturn(ApiResult.success(List.of()));
        log = new ActorHearingLog(api, () -> players, tick::get, 24.0, 32);
    }

    @Test
    void notableSoundsAreKeptCoalescedNewestFirstAndOthersDropped() {
        when(perception.heard(actor, -1, 256)).thenReturn(ApiResult.success(List.of(
                sound("minecraft:step", Optional.of(walker), 990), sound("minecraft:flap", Optional.empty(), 991),
                sound("minecraft:step", Optional.of(walker), 995), sound("minecraft:explode", Optional.empty(), 998))));
        log.poll();

        List<ActorHearingLog.Heard> heard = log.recent(actor);
        assertEquals(2, heard.size());
        assertEquals("an explosion", heard.get(0).description());
        assertEquals("footsteps", heard.get(1).description());
        assertEquals(2, heard.get(1).count());
        assertEquals(Optional.of(walker), heard.get(1).sourceEntityId());
        verify(perception).heard(actor, -1, 256);

        log.poll();
        verify(perception).heard(actor, 998, 256);
    }

    @Test
    void soundsExpireAfterTheWindowAndActorsAwayFromPlayersAreForgotten() {
        when(perception.heard(actor, -1, 256)).thenReturn(ApiResult.success(List.of(
                sound("minecraft:block_open", Optional.empty(), 1_000))));
        log.poll();
        assertEquals(1, log.recent(actor).size());

        tick.set(1_000 + ActorHearingLog.RETAINED_TICKS + 1);
        assertTrue(log.recent(actor).isEmpty());

        players.clear();
        log.poll();
        assertTrue(log.recent(actor).isEmpty());
    }

    @Test
    void manyDistinctSoundsKeepOnlyTheNewest() {
        List<HeardSound> burst = new ArrayList<>();
        for (int index = 0; index < ActorHearingLog.MAX_SOUNDS_PER_ACTOR + 4; index++) {
            burst.add(sound("minecraft:entity_damage", Optional.of(UUID.randomUUID()), 900 + index));
        }
        when(perception.heard(actor, -1, 256)).thenReturn(ApiResult.success(burst));
        log.poll();
        assertEquals(ActorHearingLog.MAX_SOUNDS_PER_ACTOR, log.recent(actor).size());
        assertEquals(burst.getLast().sourceEntityId(), log.recent(actor).getFirst().sourceEntityId());
    }

    @Test
    void noPlayersMeansNoListening() {
        players.clear();
        log.poll();
        verify(perception, never()).heard(eq(actor), anyLong(), anyInt());
        assertTrue(log.recent(actor).isEmpty());
    }

    private HeardSound sound(String key, Optional<UUID> source, long at) {
        return new HeardSound(key, player, source, 5.0, at, Instant.EPOCH.plusSeconds(at));
    }
}
