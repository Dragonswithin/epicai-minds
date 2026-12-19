package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link FirstWords}: a first word is asked only after a permitted player has looked at the
 * same resident at two polls running and is in no conversation; never for a resident Villagers
 * reports asleep, in bed, held or in danger, or one already talking; and within its bounds, one
 * per resident per player in ten minutes, a limit for the server each hour, ten seconds between
 * any two, and a minute's wait after a refusal. Off, it asks nothing. The dialogue service is a
 * mock; no model, Paper or Villagers runs.
 */
final class FirstWordsTest {
    private static final Instant NOON = Instant.parse("2026-11-14T12:00:00Z");
    private final PlayerDialogueService service = mock(PlayerDialogueService.class);
    private final UUID player = new UUID(1, 1);
    private final UUID entity = new UUID(2, 1);
    private final UUID actor = new UUID(3, 1);
    private final Map<UUID, Optional<UUID>> aims = new HashMap<>();
    private final Map<UUID, VillagerMindContext> residents = new HashMap<>();
    private final List<UUID> online = new ArrayList<>(List.of(player));
    private final List<String> log = new ArrayList<>();
    private final MutableClock clock = new MutableClock();
    private final List<UUID> near = new ArrayList<>();
    private final List<VillagerMindContext> nearby = new ArrayList<>();
    private Optional<String> warning = Optional.empty();
    private final FirstWords.Surroundings surroundings = new FirstWords.Surroundings() {
        @Override
        public List<UUID> residentsNear(UUID playerId) {
            return near;
        }

        @Override
        public Optional<String> warning(UUID actorId) {
            return warning;
        }
    };

    private FirstWords firstWords(FirstWordSettings settings) {
        when(service.speakFirst(any(), any(), any())).thenReturn(PlayerDialogueService.SPOKE_FIRST);
        aims.put(player, Optional.of(entity));
        residents.put(entity, resident(actor, "ACTIVE", "IDLE", false));
        return new FirstWords(service, () -> online, id -> aims.getOrDefault(id, Optional.empty()),
                id -> residents.containsKey(id) ? ApiResult.success(residents.get(id))
                        : ApiResult.failure(ApiOutcome.NOT_FOUND, "not_found", "None."),
                actorId -> actorId.equals(actor) ? Optional.of(entity) : Optional.empty(), surroundings,
                nearby::add, settings, clock, log::add);
    }

    @Test
    void aResidentNearAPlayerWhoMayTalkIsHandedOnSoItsSheetIsReadBeforeItSpeaks() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        aims.put(player, Optional.empty());
        near.add(entity);

        words.poll();

        assertEquals(List.of(residents.get(entity)), nearby);
        verify(service, never()).speakFirst(any(), any(), any());
    }

    @Test
    void aFirstWordIsAskedOnlyAfterTheSameResidentWasLookedAtTwice() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        words.poll();
        verify(service, never()).speakFirst(any(), any(), any());
        words.poll();
        verify(service).speakFirst(player, entity, FirstWords.CAME_UP);
        assertEquals(List.of("First word: outcome=spoken code=came_up player=" + player + " actor=" + actor), log);
    }

    @Test
    void fromPacingsFirstStepNoFirstWordIsAsked() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        when(service.pacingStep(player)).thenReturn(ai.epic.minds.runtime.budget.SpendPacing.UNASKED);
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(any(), any(), any());
        assertEquals(List.of("First word: outcome=skipped code=pace_unasked kind=came_up player=" + player
                + " entity=" + entity), log);
    }

    @Test
    void noFirstWordIsAskedWhileAnotherIsStillBeingWrittenHoweverLongAgoItBegan() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        when(service.firstWordInFlight()).thenReturn(true);
        clock.now = NOON.plus(Duration.ofMinutes(5));
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(any(), any(), any());
        assertEquals(List.of("First word: outcome=skipped code=one_at_a_time kind=came_up player=" + player
                + " entity=" + entity), log);
    }

    @Test
    void offAsleepHeldTalkingOrInAConversationItAsksNothing() {
        FirstWords off = firstWords(FirstWordSettings.OFF);
        off.poll();
        off.poll();
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        residents.put(entity, resident(actor, "SLEEPING", "RESTING", false));
        words.poll();
        words.poll();
        residents.put(entity, resident(actor, "ACTIVE", "ENGAGED", false));
        words.poll();
        residents.put(entity, resident(actor, "ACTIVE", "IDLE", true));
        words.poll();
        residents.put(entity, resident(actor, "ACTIVE", "IDLE", false));
        when(service.talking(actor)).thenReturn(true);
        words.poll();
        when(service.talking(actor)).thenReturn(false);
        when(service.inConversation(player)).thenReturn(true);
        words.poll();
        verify(service, never()).speakFirst(any(), any(), any());
        assertTrue(FirstWords.quiet(new VillagerMindContext(actor, new UUID(4, 1), "Bob", "farmer", "male", "v",
                "DAY", Optional.empty(), ApiOutcome.NOT_FOUND, "missing")), "an activity that cannot be read is quiet");
    }

    @Test
    void aFirstWordABoundStoppedSaysWhyOnceAMinuteAndEnablingSaysItsBounds() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        when(service.talking(actor)).thenReturn(true);
        words.poll();
        words.poll();
        words.poll();
        String talking = "First word: outcome=skipped code=resident_talking kind=came_up player=" + player + " entity="
                + entity;
        assertEquals(List.of(talking), log);
        clock.now = NOON.plus(FirstWords.SKIP_REPORT);
        words.poll();
        assertEquals(List.of(talking, talking), log);
        residents.remove(entity);
        words.poll();
        assertEquals("First word: outcome=skipped code=not_resident kind=came_up player=" + player + " entity="
                + entity, log.getLast());

        assertEquals("First words: on per_hour=30 pair_rest_minutes=10 one_at_a_time_seconds=10 retry_minutes=1 "
                + "look_degrees=15 talk_blocks=4.0 warn_blocks=8", FirstWords.startLine(new FirstWordSettings(true, 30),
                4.0));
    }

    @Test
    void theUsualQuietIntervalAfterAnUnansweredClickIsPrivateToThatResidentAndPlayer() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        var target = new DialogueTarget(actor, UUID.randomUUID(), entity, player, "Sam", "Elsa");
        words.restAfterSilence(target);
        UUID watcher = new UUID(1, 2);
        online.add(watcher);
        aims.put(watcher, Optional.of(entity));
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(player, entity, FirstWords.CAME_UP);
        verify(service).speakFirst(watcher, entity, FirstWords.CAME_UP);
        clock.now = NOON.plusSeconds(599);
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(player, entity, FirstWords.CAME_UP);
        clock.now = NOON.plusSeconds(600);
        words.poll();
        words.poll();
        verify(service).speakFirst(player, entity, FirstWords.CAME_UP);
    }

    @Test
    void itKeepsToItsBounds() {
        FirstWords words = firstWords(new FirstWordSettings(true, 2));
        words.poll();
        words.poll();
        verify(service, times(1)).speakFirst(any(), any(), any());

        clock.now = NOON.plus(Duration.ofMinutes(9));
        words.poll();
        words.poll();
        verify(service, times(1)).speakFirst(any(), any(), any());

        UUID other = new UUID(1, 2);
        online.add(other);
        aims.put(other, Optional.of(entity));
        clock.now = NOON.plus(Duration.ofSeconds(5));
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(other, entity, FirstWords.CAME_UP);
        clock.now = NOON.plus(Duration.ofSeconds(20));
        words.poll();
        verify(service).speakFirst(other, entity, FirstWords.CAME_UP);

        UUID third = new UUID(1, 3);
        online.add(third);
        aims.put(third, Optional.of(entity));
        clock.now = NOON.plus(Duration.ofSeconds(40));
        words.poll();
        words.poll();
        verify(service, never()).speakFirst(third, entity, FirstWords.CAME_UP);
        clock.now = NOON.plus(Duration.ofMinutes(61));
        online.remove(player);
        online.remove(other);
        words.poll();
        verify(service).speakFirst(third, entity, FirstWords.CAME_UP);
    }

    @Test
    void aRefusedFirstWordWaitsAMinute() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        when(service.speakFirst(any(), any(), any())).thenReturn("dialogue_resident_busy");
        words.poll();
        words.poll();
        assertEquals(List.of("First word: outcome=refused code=dialogue_resident_busy player=" + player
                + " actor=" + actor), log);
        clock.now = NOON.plus(Duration.ofSeconds(30));
        words.poll();
        verify(service, times(1)).speakFirst(any(), any(), any());
        clock.now = NOON.plus(Duration.ofSeconds(61));
        words.poll();
        verify(service, times(2)).speakFirst(any(), any(), any());
    }

    @Test
    void aBlowOrBuildingIsSpokenOfWhileFreshAndThenNoMore() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        aims.clear();
        words.witnessed(actor, player, true);
        words.poll();
        verify(service).speakFirst(player, entity, FirstWords.STRUCK);
        assertEquals("First word: outcome=spoken code=struck player=" + player + " actor=" + actor, log.getLast());

        UUID other = new UUID(1, 2);
        online.add(other);
        words.witnessed(actor, other, false);
        clock.now = NOON.plus(Duration.ofSeconds(31));
        words.poll();
        verify(service, never()).speakFirst(other, entity, FirstWords.BUILT);
        FirstWords off = firstWords(FirstWordSettings.OFF);
        off.witnessed(actor, player, true);
        off.poll();
        verify(service, times(1)).speakFirst(any(), any(), any());
    }

    @Test
    void aResidentNearAPlayerWarnsOfNightOrDanger() {
        FirstWords words = firstWords(new FirstWordSettings(true, 30));
        aims.clear();
        near.add(entity);
        words.poll();
        verify(service, never()).speakFirst(any(), any(), any());
        warning = Optional.of(FirstWords.NIGHT);
        words.poll();
        verify(service).speakFirst(player, entity, FirstWords.NIGHT);
        clock.now = NOON.plus(Duration.ofMinutes(5));
        words.poll();
        verify(service, times(1)).speakFirst(any(), any(), any());
    }

    private static VillagerMindContext resident(UUID actor, String phase, String occupation, boolean inBed) {
        return new VillagerMindContext(actor, new UUID(4, 1), "Bob", "farmer", "male", "v", "DAY",
                Optional.of(new VillagerMindContext.Activity("ACTIVE", true, phase, false, occupation, 1,
                        Optional.empty(), inBed)), ApiOutcome.SUCCESS, "ok");
    }

    private static final class MutableClock extends Clock {
        Instant now = NOON;

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
