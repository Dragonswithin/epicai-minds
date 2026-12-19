package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.budget.SpendPacing;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ResidentFarewell} through {@link PlayerDialogueService}: a resident
 * that must leave a talk (its whole length run, its sleep, a starving neighbour, its village's
 * alarm, a hold its owner will not renew) says goodbye in its own words, once, as a turn, and the
 * talk ends and is remembered; when its words cannot come (too late, failed, pacing's first step,
 * an end at once) the plain goodbye chosen in code is said instead and never remembered; and a
 * talk refused at its start because the resident has just left is refused with that reason. The
 * hold port, the dialogue port and the mind are fakes; nothing reaches a server or a model.
 */
final class ResidentFarewellTest {
    private static final ResidentHoldPort.Leaving STARVING = new ResidentHoldPort.Leaving(
            ResidentHoldPort.FEEDS_NEIGHBOUR, Optional.of("Declan"), 100, 100);
    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
    private VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male",
            "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    private Optional<ResidentHoldPort.Leaving> leaving = Optional.empty();
    private ResidentHoldPort.Result renewal = ResidentHoldPort.Result.held(UUID.randomUUID(), "accepted");
    private PlayerDialogueService service;
    private DialogueTarget joiner;
    private boolean publishable = true;
    private boolean withinEarshot = true;
    private PlayerDialoguePort.Presence currentPresence = PlayerDialoguePort.Presence.PRESENT;
    private java.util.Set<UUID> lastParticipants = java.util.Set.of();

    @Test
    void aResidentCalledAwayToAStarvingNeighbourSaysSoOnceAndTheTalkEndsAndIsRemembered() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(STARVING);

        sweeps(1);
        assertEquals(2, requests.size(), "one word, asked as a turn");
        assertTrue(requests.getLast().input().contains("Declan is starving"), requests.getLast().input());
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Forgive me, I must go."));
        drain();

        assertTrue(sent.contains("Forgive me, I must go."));
        assertFalse(service.inConversation(player), "its word ends the talk as a goodbye does");
        String actorId = " actor=" + actor.toString().substring(0, 8);
        assertEquals(List.of("Resident farewell: said=own why=neighbour" + actorId,
                "Conversation ended: reason=resident_left_neighbour" + actorId), logged);
        verify(writer).remember(any(), argThat(turns -> turns.size() == 2 && turns.getFirst().playerSpoke()
                && !turns.getLast().playerSpoke() && turns.getLast().playerLine().isEmpty()), any());
        assertFalse(RecollectionChecks.saidByPlayer("Declan", List.of(new PublishedDialogue(UUID.randomUUID(), actor,
                character, player, "Sam", "[I am Declan]", "Bye.", Instant.EPOCH, false)), "Bob"),
                "a stage direction is no player's words");
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Set<UUID>> with = org.mockito.ArgumentCaptor.forClass(java.util.Set.class);
        verify(minds, times(2)).recall(any(), anyInt(), with.capture());
        assertEquals(java.util.Set.of(player), with.getAllValues().getLast(), "a stage direction asks after nobody");
        sweeps(10);
        assertEquals(2, requests.size(), "one word for each talk so ended");
    }

    @Test
    void aWordThatMissesTheGraceIsReplacedByThePlainGoodbyeAndNeverSaidLate() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(STARVING);

        sweeps(1);
        assertEquals(2, requests.size());
        sweeps(5);
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Too late to say."));
        drain();

        assertFalse(sent.contains("Too late to say."), "nothing is said late");
        assertTrue(logged.contains("Resident farewell: said=plain why=neighbour cause=too_late actor="
                + actor.toString().substring(0, 8)), logged.toString());
        assertEquals("Sorry, Declan is starving and I must go and feed them. Goodbye!", sent.getLast());
        assertFalse(service.inConversation(player));
        assertFalse(notices.contains("Bob has gone to feed a starving neighbour, so the conversation has ended."),
                notices.toString());
        verify(writer).remember(any(), argThat(turns -> turns.size() == 1), any());
    }

    @Test
    void aFailedWordIsReplacedByThePlainGoodbye() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.DAY_OVER, Optional.empty(), 100, 100));

        sweeps(1);
        assertTrue(requests.getLast().input().contains("time for you to sleep"), requests.getLast().input());
        generations.getLast().complete(LanguageModelResult.unavailable(requests.getLast(), "model_busy"));
        drain();

        assertEquals("I need some sleep. Goodbye!", sent.getLast());
        assertTrue(logged.getFirst().startsWith("Resident farewell: said=plain why=sleep cause=turn_failed"), logged.toString());
        assertFalse(service.inConversation(player));
    }

    @Test
    void aNightGuardsSleepFarewellDoesNotClaimItIsNight() {
        resident = new VillagerMindContext(actor, character, "Bob", "guard", "male",
                "home", "NIGHT_GUARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.DAY_OVER, Optional.empty(), 100, 100));

        sweeps(1);

        assertTrue(requests.getLast().input().contains("time for you to sleep"), requests.getLast().input());
        assertFalse(requests.getLast().input().contains("for the night"), requests.getLast().input());
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "My watch is over. Goodbye."));
        drain();

        assertFalse(service.inConversation(player));
        assertTrue(logged.stream().anyMatch(line -> line.contains("reason=resident_left_sleep")), logged.toString());
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void fromPacingsFirstStepThePlainGoodbyeIsSaidWithNoRequest() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        when(minds.pacingStep(any())).thenReturn(SpendPacing.UNASKED);
        leaving = Optional.of(STARVING);

        sweeps(1);

        assertEquals(1, requests.size(), "unasked talk is the first to go under pacing");
        assertTrue(logged.getFirst().startsWith("Resident farewell: said=plain why=neighbour cause=pacing"), logged.toString());
        assertEquals("Sorry, Declan is starving and I must go and feed them. Goodbye!", sent.getLast());
        assertFalse(service.inConversation(player));
    }

    @Test
    void anEndAtOnceHasThePlainGoodbyeAndAnUnknownReasonIsBeingCalledAway() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.VILLAGE_ALARMED, Optional.empty(), 0, 0));

        sweeps(1);

        assertEquals(1, requests.size(), "no time for its own words");
        assertEquals("Something's wrong in the village, I have to go!", sent.getLast());
        assertFalse(notices.contains("Bob has gone to answer the village's alarm, so the conversation has ended."),
                notices.toString());
        assertEquals(ResidentFarewell.Why.CALLED, ResidentFarewell.Why.of("moving_house"));
    }

    @Test
    void anAlarmFarewellThatCannotBeDeliveredClosesSilently() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        publishable = false;
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.VILLAGE_ALARMED, Optional.empty(), 0, 0));
        sweeps(2);
        assertFalse(service.inConversation(player));
        assertFalse(sent.contains("Something's wrong in the village, I have to go!"));
        assertTrue(logged.stream().anyMatch(log -> log.contains("said=none why=alarm cause=publication_refused")));
        assertFalse(logged.stream().anyMatch(log -> log.contains("said=plain why=alarm")));
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void aTalkThatHasRunItsLengthEndsWithTheResidentsOwnGoodbyeALittleBefore() {
        talk(1);

        sweeps((1_200 - ResidentFarewell.GRACE_TICKS) / PlayerDialogueService.SWEEP_PERIOD_TICKS - 1);
        assertEquals(1, requests.size(), "not yet");
        sweeps(1);
        assertEquals(2, requests.size(), "its leave is taken five seconds before the bound");
        assertTrue(requests.getLast().input().contains("get back to your day"), requests.getLast().input());
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Well, the fields call."));
        drain();

        assertTrue(sent.contains("Well, the fields call."));
        assertFalse(service.inConversation(player));
    }

    @Test
    void aRenewalRefusedAfterTheHoldEndsTheTalkWithAGoodbyeAndNoWalkOffNotice() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        renewal = ResidentHoldPort.Result.refused(ResidentHoldPort.Status.CONFLICT, "resident_requested");

        sweeps(ConversationHolds.RENEW_TICKS / PlayerDialogueService.SWEEP_PERIOD_TICKS + 1);

        assertEquals("I'm needed elsewhere, I have to run. Goodbye!", sent.getLast());
        assertFalse(service.inConversation(player));
        assertTrue(notices.stream().noneMatch(line -> line.contains("may walk off")), notices.toString());
        assertFalse(notices.contains("Bob has been called away, so the conversation has ended."), notices.toString());
    }

    @Test
    void anEndWithNoTimeWhileTheirReplyIsBeingWrittenSaysThePlainGoodbyeAndSaysWhy() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        var transcript = new java.util.ArrayList<ai.epic.minds.runtime.review.ConversationEntry>();
        service.recordConversations(transcript::add);
        service.say(player, entity, "And the weather?");
        drain();
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.FEEDS_NEIGHBOUR, Optional.of("Declan"), 40, 40));

        sweeps(1);

        assertEquals("Sorry, Declan is starving and I must go and feed them. Goodbye!", sent.getLast());
        assertEquals(sent.getLast(), transcript.stream().filter(row -> row.source().equals("plain_goodbye")).findFirst().orElseThrow().text());
        assertTrue(logged.getFirst().startsWith("Resident farewell: said=plain why=neighbour cause=reply_pending"),
                logged.toString());
    }

    @Test
    void aPlayersOwnGoodbyeEndsItsPartAsAGoodbye() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        service.say(player, entity, "Thanks, goodbye Bob!");
        drain();
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Farewell, Sam."));
        drain();

        assertEquals(List.of("Conversation ended: reason=goodbye actor=" + actor.toString().substring(0, 8)), logged);
    }

    @Test
    void nobodyJoinsATalkThatIsEnding() {
        talk(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        leaving = Optional.of(STARVING);
        sweeps(1);
        UUID other = UUID.randomUUID();
        DialogueTarget joining = new DialogueTarget(actor, character, entity, other, "Ann", "Bob");
        joiner = joining;

        DialogueTurnResult result = service.say(other, entity, "Hi Bob").join();

        assertEquals("dialogue_resident_leaving", result.reason());
    }

    @Test
    void aRealFlightDuringAnUnansweredInvitationWarnsOnceOverheadBeforeAnyRangeOrLostHoldDecision() {
        build(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, FirstWords.CAME_UP));
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello there."));
        drain();
        currentPresence = PlayerDialoguePort.Presence.OUT_OF_RANGE;
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.THREAT_FLIGHT, Optional.empty(), 0, 0));
        sweeps(3);
        assertEquals(List.of("Hello there.", "Look out! I have to get away!"), sent);
        assertEquals(Set.of(player), lastParticipants, "The addressed warning reaches the visitor without taking chat focus");
        assertTrue(notices.isEmpty());
        assertFalse(service.inConversation(player));
        assertEquals(1, requests.size(), "the warning never asks a provider");
        org.mockito.Mockito.verifyNoInteractions(writer);
    }

    @Test
    void aPlayersClickedConversationEndsSilentlyWhenARealFlightIsAlreadyBeyondEarshot() {
        build(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        service.open(player, entity);
        withinEarshot = false;
        currentPresence = PlayerDialoguePort.Presence.OUT_OF_RANGE;
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.THREAT_FLIGHT, Optional.empty(), 0, 0));
        sweeps(3);
        assertFalse(service.inConversation(player));
        assertTrue(notices.isEmpty());
        assertTrue(sent.isEmpty());
        assertTrue(requests.isEmpty());
        org.mockito.Mockito.verifyNoInteractions(writer);
    }

    @Test
    void anOrdinaryResidentDepartureDuringAnIgnoredInvitationSkipsTheSafetyWarning() {
        build(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello there."));
        drain();
        currentPresence = PlayerDialoguePort.Presence.RESIDENT_LEFT_RANGE;
        sweeps(3);
        assertEquals(List.of("Hello there."), sent);
        assertTrue(notices.isEmpty());
        assertFalse(service.inConversation(player));
        org.mockito.Mockito.verifyNoInteractions(writer);
    }

    @Test
    void losingTheInvitationHoldEndsItQuietly() {
        build(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, FirstWords.CAME_UP));
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello there."));
        drain();
        leaving = Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.HOLD_ENDED, Optional.empty(), 0, 0));

        sweeps(10);

        assertFalse(service.inConversation(player), "a resident that left cannot keep an invitation open");
        assertEquals(List.of("Hello there."), sent);
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void aTalkIsNotOpenedWithAResidentJustGoneToFeedANeighbour() {
        renewal = ResidentHoldPort.Result.refused(ResidentHoldPort.Status.CONFLICT, ResidentHoldPort.FEEDS_NEIGHBOUR);
        build(PlayerDialogueSettings.DEFAULT_MAX_TALK_MINUTES);

        DialogueTurnResult result = service.say(player, entity, "Hello").join();

        assertEquals("dialogue_resident_left_feeds_neighbour", result.reason());
        assertTrue(requests.isEmpty());
        assertFalse(service.inConversation(player));
        assertTrue(notices.isEmpty(), notices.toString());
    }

    private void talk(int maxTalkMinutes) {
        build(maxTalkMinutes);
        service.say(player, entity, "Hello");
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Good day."));
        drain();
    }

    private void build(int maxTalkMinutes) {
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(actor, character)));
        when(minds.captureResident(any())).thenReturn(ApiResult.success(resident));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.<Binding>getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, resident));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        ResidentHoldPort holds = new ResidentHoldPort() {
            public Optional<Standing> observedStanding(UUID holdId) { return Optional.of(Standing.EFFECTIVE); }
            @Override
            public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
                return renewal;
            }

            @Override
            public Optional<Leaving> leaving(UUID holdId) {
                return leaving;
            }

            @Override
            public boolean release(UUID holdId) {
                return true;
            }
        };
        service = new PlayerDialogueService(minds, new Port(), callbacks::add, () -> true,
                Clock.fixed(Instant.parse("2026-11-15T21:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300, true, true, 12.0, 4, true, false,
                        maxTalkMinutes), writer,
                new ConversationHolds(() -> Optional.of(holds), () -> true, callbacks::add, line -> { }), ConversationActions.none(), TurnKnowledge.plain(),
                logged::add);
    }

    private void sweeps(int count) {
        for (int index = 0; index < count; index++) {
            service.sweep();
            drain();
        }
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    private final class Port implements PlayerDialoguePort {
        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID body) {
            return ApiResult.success(joiner != null && joiner.playerId().equals(playerId) ? joiner : target);
        }

        @Override
        public boolean publish(DialogueTarget to, String text) {
            if (!publishable) { return false; }
            sent.add(text);
            return true;
        }

        @Override
        public ApiResult<DialogueTarget> captureHeard(UUID id, UUID body) {
            return withinEarshot ? capture(id, body)
                    : ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "out_of_range", "Too far.");
        }

        @Override
        public boolean publish(DialogueTarget to, String text, List<UUID> heard, java.util.Set<UUID> participants) {
            lastParticipants = participants;
            return publish(to, text);
        }

        @Override
        public Presence presence(DialogueTarget of) {
            return currentPresence;
        }

        @Override
        public void notice(UUID playerId, String text) {
            notices.add(text);
        }
    }
}
