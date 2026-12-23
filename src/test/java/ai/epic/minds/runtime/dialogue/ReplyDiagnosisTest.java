package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelState;
import ai.epic.minds.memory.MemoryStorageState;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.budget.SpendRefusal;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Compares {@link ReplyDiagnosis} with what really becomes of a click or a line: for every rule the
 * conversations own, the code it names is the one {@link PlayerDialogueService} then answers with.
 * The provider's, the database's and the spend budget's own states are given, as their own tests prove
 * them. It also shows that asking opens, sends, notes and tells nothing.
 */
final class ReplyDiagnosisTest extends PlayerDialogueTestFixture {
    private static final LanguageModelState MODEL = new LanguageModelState(0, 2, 0, 8, false, Optional.empty(),
            Optional.of(Duration.ofSeconds(4)));
    private static final ParticipantCapture.Finding NEAR = new ParticipantCapture.Finding("distance", true,
            "2.0 blocks apart; the limit is 6.0", "at most dialogue.max-distance-blocks apart in the same world");
    private final MemoryStorageState storage = new MemoryStorageState(0, 128, false, Optional.empty(), Optional.of(now));
    private ParticipantCapture.Examination examined = new ParticipantCapture.Examination(List.of(NEAR), Optional.empty());
    private Boolean askedForSight;
    private PlayerDialogueSettings settings;

    @BeforeEach
    void everythingWorks() {
        serve(8, 4, 4);
        state(List.of(MODEL), storage);
    }

    @Test
    void withNothingInTheWayOnlyTheMissingConversationIsNamedAndAskingLeavesNoTrace() {
        ReplyDiagnosis.Answer found = explain();

        verify(minds).explainSpend(player, actor);
        verify(minds).state();
        verifyNoMoreInteractions(minds);
        assertEquals(0, port.captures);
        assertTrue(port.notices.isEmpty() && requests.isEmpty() && callbacks.isEmpty());
        assertEquals(new ReplyDiagnosis.Talks(0, 0), diagnosis().talks());
        assertTrue(diagnosis().lastResident(player).isEmpty(), "asking is no try");
        assertEquals(List.of("distance", "spend_caps", "conversation_room", "previous_line", "dialogue.max-pending-turns",
                "inference.max-pending-requests", "provider_queue", "provider_answers", "memory.max-pending-operations",
                "database_answers", "conversation_open"), found.checks().stream().map(ReplyDiagnosis.Check::rule).toList());
        ReplyDiagnosis.Check open = found.obstacle().orElseThrow();
        assertEquals("conversation_open", open.rule());
        assertFalse(open.certain(), "a named reply or a click opens one");
        assertTrue(askedForSight, "opening a conversation needs the resident's sight");
        assertTrue(found.unknown().stream().anyMatch(gap -> gap.startsWith("Whether the resident is asleep")));

        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertTrue(explain().obstacle().isEmpty());
        assertFalse(askedForSight, "going on with one does not");
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Good morning.");
        drain();
        complete(0, "Good morning to you.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status(), "no obstacle was named and a reply came");
    }

    @Test
    void aFullServerAndATakenResidentAreNamedWithTheCodeAClickThenGets() {
        serve(1, 1, 4);
        UUID other = UUID.randomUUID();
        assertEquals(PlayerDialogueService.OPENED, service.open(other, addResident(other)));
        ReplyDiagnosis.Check full = unmet("conversation_room");
        assertEquals("0 of 4 players with this resident, 1 of 1 conversations on the server", full.seen());
        assertEquals("dialogue_session_capacity", service.open(player, entity));
        assertEquals(Optional.of("dialogue_session_capacity"), full.code());

        serve(8, 4, 1);
        assertEquals(PlayerDialogueService.OPENED, service.open(other, entity));
        ReplyDiagnosis.Check taken = unmet("conversation_room");
        assertEquals("1 of 1 players with this resident, 1 of 8 conversations on the server", taken.seen());
        assertEquals(taken.code(), Optional.of(service.open(player, entity)));
        assertEquals(taken, explain().obstacle().orElseThrow());
    }

    @Test
    void aLineStillBeingAnsweredAndTooManyOfThemAreNamedWithTheCodeTheNextLineGets() {
        service.open(player, entity);
        service.say(player, entity, "Good morning.");
        drain();
        ReplyDiagnosis.Check waiting = unmet("previous_line");
        assertEquals(Optional.of(service.say(player, entity, "Hello?").join().reason()), waiting.code());
        complete(0, "Good morning.");
        assertTrue(explain().obstacle().isEmpty());

        serve(8, 1, 4);
        UUID other = UUID.randomUUID();
        UUID elsewhere = addResident(other);
        service.open(other, elsewhere);
        service.say(other, elsewhere, "Good morning.");
        drain();
        service.open(player, entity);
        ReplyDiagnosis.Check capacity = unmet("dialogue.max-pending-turns");
        assertEquals("1 of 1 lines being answered", capacity.seen());
        assertEquals(Optional.of(service.say(player, entity, "Hello?").join().reason()), capacity.code());
        assertEquals(new ReplyDiagnosis.Talks(2, 1), diagnosis().talks());
    }

    @Test
    void theFirstRuleOfThePlayersAndTheBodyThatFailsIsNamedAndTheRestIsSaidToBeUnknown() {
        examined = new ParticipantCapture.Examination(List.of(new ParticipantCapture.Finding("permission", false,
                "epicai.minds.talk is false", "the permission epicai.minds.talk")), Optional.of("player_dialogue_participant_unavailable"));
        ReplyDiagnosis.Check permission = explain().obstacle().orElseThrow();
        assertEquals("permission", permission.rule());
        assertTrue(permission.certain());
        assertEquals("epicai.minds.talk is false", permission.seen());
        assertEquals("the permission epicai.minds.talk", permission.needs());
        assertEquals(Optional.of("dialogue_target_unavailable"), permission.code());
        assertTrue(explain().unknown().getFirst().startsWith("The rules for the player's and the resident's bodies that come after"));

        examined = new ParticipantCapture.Examination(List.of(new ParticipantCapture.Finding("dialogue_enabled", false,
                "dialogue.enabled is false", "dialogue.enabled: true when the server starts")), Optional.of("player_dialogue_disabled"));
        assertEquals(Optional.of("dialogue_disabled"), explain().obstacle().orElseThrow().code());

        examined = new ParticipantCapture.Examination(List.of(NEAR), Optional.of("player_dialogue_capture_failed"));
        assertEquals("participants_readable", explain().obstacle().orElseThrow().rule());
    }

    @Test
    void aSpendCapIsNamedByItsKeyWithWhatItSawAndWhenItClears() {
        when(minds.explainSpend(player, actor)).thenReturn(Optional.of(new SpendRefusal("spend_player_rate",
                "budget.player.requests-per-minute", "12 requests in the last 60 seconds", "12 requests in any 60 seconds",
                Optional.of(now.plusSeconds(20)))));

        assertEquals(new ReplyDiagnosis.Check("budget.player.requests-per-minute", false, true,
                "12 requests in the last 60 seconds", "no more than 12 requests in any 60 seconds. Wait up to a minute.",
                Optional.of("spend_player_rate"), Optional.of(now.plusSeconds(20))), explain().obstacle().orElseThrow());
    }

    @Test
    void aProviderThatIsOffFullOrClosedStopsEveryReplyAndOneThatFailedLastOnlyMayNot() {
        state(List.of(), storage);
        ReplyDiagnosis.Check off = explain().obstacle().orElseThrow();
        assertEquals("inference.mode", off.rule());
        assertTrue(off.certain());
        assertEquals(Optional.of("dialogue_generation_unavailable"), off.code());

        state(List.of(new LanguageModelState(2, 2, 8, 8, false, Optional.empty(), Optional.empty())), storage);
        ReplyDiagnosis.Check full = unmet("provider_queue");
        assertEquals("2 of 2 requests running, 8 of 8 waiting", full.seen());
        assertEquals(Optional.of("model_queue_full"), full.code());

        state(List.of(new LanguageModelState(0, 2, 0, 8, true, Optional.empty(), Optional.empty())), storage);
        assertEquals(Optional.of("model_closed"), unmet("provider_queue").code());

        LanguageModelState failing = new LanguageModelState(0, 2, 0, 8, false,
                Optional.of(new LanguageModelState.Failure("model_transport_failed", Duration.ofSeconds(9))), Optional.empty());
        state(List.of(MODEL, failing), storage);
        ReplyDiagnosis.Check failed = unmet("provider_answers");
        assertFalse(failed.certain());
        assertEquals("model_transport_failed 9 seconds ago, and no usable reply since", failed.seen());
        state(List.of(failing, MODEL), storage);
        assertTrue(explain().checks().stream().filter(check -> check.rule().equals("provider_answers")).allMatch(ReplyDiagnosis.Check::met),
                "the last model is the one a player's line goes to");

        when(minds.state()).thenReturn(new ActorMindService.State(32, 32, false, List.of(MODEL), storage));
        assertEquals("32 of 32 requests under way", unmet("inference.max-pending-requests").seen());
    }

    @Test
    void aDatabaseThatStoppedOrIsFullStopsEveryReplyAndOneThatFailedLastOnlyMayNot() {
        state(List.of(MODEL), new MemoryStorageState(0, 128, true, Optional.empty(), Optional.empty()));
        assertEquals("the storage worker has stopped", unmet("memory.max-pending-operations").seen());
        state(List.of(MODEL), new MemoryStorageState(128, 128, false, Optional.empty(), Optional.empty()));
        ReplyDiagnosis.Check full = unmet("memory.max-pending-operations");
        assertTrue(full.certain());
        assertEquals(Optional.of("dialogue_recall_unavailable"), full.code());

        state(List.of(MODEL), new MemoryStorageState(0, 128, false,
                Optional.of(new MemoryStorageState.Failure("PSQLException, SQLSTATE 08006", now.plusMillis(250))), Optional.empty()));
        ReplyDiagnosis.Check failed = unmet("database_answers");
        assertFalse(failed.certain());
        assertEquals("PSQLException, SQLSTATE 08006 at 2026-10-12T12:00:00Z, and no success since", failed.seen());
    }

    @Test
    void aSleepingResidentIsNamedAsUnlikelyBecauseItOpensAndSoonTakesItsLeave() {
        asleep("SLEEPING", true);
        ReplyDiagnosis.Check asleep = unmet("resident_awake");
        assertFalse(asleep.certain());
        assertEquals("phase SLEEPING, off duty, in bed", asleep.seen());
        assertEquals(Optional.of("dialogue_resident_left_day_over"), asleep.code());

        asleep("ACTIVE", false);
        assertTrue(explain().checks().stream().filter(check -> check.rule().equals("resident_awake")).allMatch(ReplyDiagnosis.Check::met));
    }

    @Test
    void aTryThatFailedStaysReadableAfterAReplyAndLeadsBackToItsResident() {
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("down")))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        service.open(player, entity);
        CompletableFuture<DialogueTurnResult> lost = chat("Good morning.");
        assertEquals("dialogue_recall_unavailable", lost.join().reason());
        LastAttempts.Tries tries = explain().tries().orElseThrow();
        assertEquals(new LastAttempts.Attempt(entity, "dialogue_recall_unavailable", now), tries.latest());
        assertEquals(Optional.of(actor), diagnosis().lastResident(player));

        chat("Good morning.");
        complete(0, "Good morning.");
        tries = explain().tries().orElseThrow();
        assertEquals("dialogue_published", tries.latest().code());
        assertEquals("dialogue_recall_unavailable", tries.unanswered().orElseThrow().code());
        assertEquals(Optional.of(entity), explain().body());

        residents.clear();
        assertTrue(diagnosis().lastResident(player).isEmpty(), "its resident is gone");
        assertEquals("villagers_resident_not_found", diagnosis().explain(player, actor).code());
    }

    /** A line typed in chat, which is how a player's words arrive and what counts as a try. */
    private CompletableFuture<DialogueTurnResult> chat(String text) {
        CompletableFuture<DialogueTurnResult> turn = service.sayFromChat(service.chatFocus(player).orElseThrow(), text).orElseThrow();
        drain();
        return turn;
    }

    /** The answer for the fixture's player and resident; every code it names has an explanation. */
    private ReplyDiagnosis.Answer explain() {
        ReplyDiagnosis.Answer answer = diagnosis().explain(player, actor).value().orElseThrow();
        for (ReplyDiagnosis.Check check : answer.checks()) {
            assertEquals(!check.met(), check.code().isPresent(), check.rule());
            check.code().ifPresent(code -> assertNotEquals(ReplyCodes.of("no_such_code"), ReplyCodes.of(code), code));
        }
        return answer;
    }

    private ReplyDiagnosis.Check unmet(String rule) {
        ReplyDiagnosis.Check found = explain().checks().stream().filter(check -> check.rule().equals(rule)).findFirst().orElseThrow();
        assertFalse(found.met(), rule);
        return found;
    }

    private ReplyDiagnosis diagnosis() {
        return new ReplyDiagnosis(service, minds, settings, (who, body, sight) -> {
            assertEquals(player, who);
            assertEquals(entity, body);
            askedForSight = sight;
            return examined;
        }, this::named, body -> Optional.ofNullable(port.targets.get(body)).map(target -> named(target.actorId())).orElseThrow(),
                id -> port.targets.values().stream().filter(target -> target.actorId().equals(id)).map(DialogueTarget::entityId).findFirst());
    }

    private ApiResult<VillagerMindContext> named(UUID id) {
        VillagerMindContext found = residents.get(id);
        return found != null ? ApiResult.success(found)
                : ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_resident_not_found", "No recorded resident.");
    }

    private void serve(int sessions, int pendingTurns, int playersPerResident) {
        settings = new PlayerDialogueSettings(true, sessions, pendingTurns, 6, 24, 32, 300, true, true, 12, playersPerResident);
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock, settings, writer, unheld(),
                ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    private void state(List<LanguageModelState> models, MemoryStorageState database) {
        when(minds.state()).thenReturn(new ActorMindService.State(0, 32, false, models, database));
    }

    private void asleep(String phase, boolean inBed) {
        residents.put(actor, new VillagerMindContext(actor, character, "Bob", "farmer", "male", "home", "STANDARD",
                Optional.of(new VillagerMindContext.Activity("ACTIVE", true, phase, false, "IDLE", 1, Optional.empty(), inBed)),
                ApiOutcome.SUCCESS, "ok"));
    }
}
