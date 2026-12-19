package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;

/**
 * Exercises session isolation and asynchronous player dialogue with deterministic fake boundaries.
 * Captures and sends assert server-thread admission; manually drained callbacks expose cancellation,
 * stale-profile/body windows and dispatcher rejection without Paper, threads, sockets or a database.
 * Mock mind and memory owners make publication receipts, bounded transient history and what a
 * conversation hands over to be remembered observable without treating any generated claim as
 * world fact.
 * Typed prompts use the real pure grounding step inside the mocked generation boundary.
 */
final class PlayerDialogueServiceTest extends PlayerDialogueTestFixture {
    @Test
    void aPublishedModelReplyAuditsTheAbsenceOfAnAction() {
        var detached = mock(ai.epic.minds.runtime.DetachedMind.class);
        when(minds.detached()).thenReturn(detached);
        List<String> proposals = new ArrayList<>();
        ConversationActions observed = new ConversationActions(Optional::empty,
                ignored -> ActionSenses.NOTHING, (id, text) -> { }, proposals::add);
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6), writer, unheld(), observed,
                TurnKnowledge.plain(), ignored -> { });
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello Bob");
        drain();
        complete(0, "Hello, Sam.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        verify(detached).rememberMeeting(new ai.epic.minds.memory.PlayerMeeting(turn.join().receipt().orElseThrow().turnId(), actor, character, player, now));
        assertEquals(List.of("Resident proposal: kind=none outcome=none player=" + player + " actor=" + actor),
                proposals);
    }

    @Test
    void aReplyThatCannotBePublishedLeavesNoProposalAuditOrAction() {
        List<String> proposals = new ArrayList<>();
        ConversationActions observed = new ConversationActions(Optional::empty,
                ignored -> ActionSenses.NOTHING, (id, text) -> { }, proposals::add);
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6), writer, unheld(), observed,
                TurnKnowledge.plain(), ignored -> { });
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello Bob");
        drain();
        port.available = false;
        complete(0, "Hello, Sam.");
        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, turn.join().status());
        assertTrue(port.sent.isEmpty());
        assertTrue(proposals.isEmpty());
    }

    @Test
    void fromPacingsMemoryStepATalkOfALineOrTwoIsNotRemembered() {
        when(minds.pacingStep(any())).thenReturn(ai.epic.minds.runtime.budget.SpendPacing.MEMORY);
        service.say(player, entity, "Hello Bob");
        drain();
        complete(0, "Hello, Sam.");
        service.end(player);
        verify(writer, never()).remember(any(), any(), any());
    }

    @Test
    void aPublishedTurnIsAnExactReceiptAndIsRememberedOnlyWhenItsConversationEnds() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello Bob");
        assertFalse(turn.isDone());
        drain();
        complete(0, "Hello, Sam.");

        DialogueTurnResult result = turn.join();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, result.status());
        PublishedDialogue receipt = result.receipt().orElseThrow();
        assertEquals(character, receipt.characterId());
        assertEquals(player, receipt.playerId());
        assertEquals("Hello Bob", receipt.playerText());
        assertEquals("Hello, Sam.", receipt.residentText());
        assertEquals(now, receipt.publishedAt());
        assertEquals(List.of("Hello, Sam."), port.sent);
        assertEquals(3, port.captures);
        verify(writer, never()).remember(any(), any(), any());

        service.end(player);

        verify(writer).remember(eq(target(actor, character, entity, player)), eq(List.of(receipt)), any());
        service.end(player);
        verify(writer, times(1)).remember(any(), any(), any());
    }

    @Test
    void turningToAnotherResidentEndsTheFirstTalkAndSaysSo() {
        UUID otherEntity = addResident(player);
        service.say(player, entity, "Hello Bob");
        drain();
        complete(0, "Hello, traveller.");

        assertEquals(PlayerDialogueService.OPENED, service.open(player, otherEntity));

        assertEquals(Optional.of(otherEntity), service.partner(player));
        assertTrue(port.notices.isEmpty(), port.notices.toString());
        verify(writer).remember(argThat(target -> target.entityId().equals(entity)), any(), any());
    }

    @Test
    void aSwitchAskedForWhileAReplyIsWrittenWaitsForItAndIsThenMade() {
        UUID otherEntity = addResident(player);
        service.say(player, entity, "Hello Bob");
        drain();

        // Before, a right-click on another resident here was refused as dialogue_turn_pending.
        assertEquals(PlayerDialogueService.SWITCHING, service.open(player, otherEntity));
        CompletableFuture<DialogueTurnResult> line = service.say(player, otherEntity, "And you, what do you sell?");
        assertFalse(line.isDone(), "the line to the other waits for the reply");
        complete(0, "Hello, traveller.");

        assertEquals(List.of("Hello, traveller."), port.sent, "the awaited reply is still heard");
        assertEquals(Optional.of(otherEntity), service.partner(player), "then the switch is made");
        drain();
        complete(1, "Bread and wheat.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, line.join().status());
    }

    @Test
    void turningBackToTheFirstResidentGivesUpAWaitingSwitch() {
        UUID otherEntity = addResident(player);
        service.say(player, entity, "Hello Bob");
        drain();
        assertEquals(PlayerDialogueService.SWITCHING, service.open(player, otherEntity));

        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity), "the last turn decides");
        complete(0, "Hello, traveller.");

        assertEquals(Optional.of(entity), service.partner(player), "the player stays with the first");
        assertTrue(port.notices.isEmpty(), port.notices.toString());
    }

    @Test
    void aFirstWordIsNotSpokenToAPlayerAlreadyTalking() {
        service.open(player, entity);
        assertEquals("dialogue_player_talking", service.speakFirst(player, entity, FirstWords.CAME_UP));
        assertTrue(requests.isEmpty());
    }

    @Test
    void callbacksNeverReadLiveStateBeforeReturningToMain() {
        CompletableFuture<List<ActorMemoryEntry>> recalled = new CompletableFuture<>();
        when(minds.recall(any(), anyInt(), any())).thenReturn(recalled);
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        mainThread.set(false);
        recalled.complete(List.of());
        assertEquals(1, port.captures);
        assertTrue(requests.isEmpty());
        mainThread.set(true);
        drain();
        mainThread.set(false);
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello."));
        assertTrue(port.sent.isEmpty());
        mainThread.set(true);
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
    }

    @Test
    void offThreadDisabledAndMalformedAdmissionDoNotTouchCollaborators() {
        mainThread.set(false);
        assertEquals("dialogue_server_thread_required", service.say(player, entity, "Hi").join().reason());
        mainThread.set(true);
        PlayerDialogueService disabled = new PlayerDialogueService(minds, port, callbacks::add,
                mainThread::get, clock, new PlayerDialogueSettings(false, 8, 4, 6), writer, unheld(), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        assertEquals("dialogue_disabled", disabled.say(player, entity, "Hi").join().reason());
        assertEquals("dialogue_input_filtered_empty", service.say(player, entity, " ").join().reason());
        for (String invalid : List.of("x".repeat(513))) {
            assertEquals("dialogue_input_invalid", service.say(player, entity, invalid).join().reason());
        }
        verifyNoInteractions(minds, writer);
        assertEquals(0, port.captures);
    }

    @Test
    void aResidentSetToOnePlayerAtATimeStaysWithThatPlayerUntilTheyLeave() {
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300, true, true, 12.0, 1), writer, unheld(), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        assertFalse(service.talking(actor));
        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hello");
        assertTrue(service.talking(actor), "nothing else should speak for a resident in a player's conversation");
        assertFalse(service.say(player, addResident(player), "Again").isDone(),
                "a line to another resident waits for the reply instead of being refused");
        UUID other = UUID.randomUUID();
        assertEquals("dialogue_actor_in_use", service.say(other, entity, "Hello").join().reason());
        service.end(player);
        assertEquals(DialogueTurnResult.Status.CANCELLED, first.join().status());
        assertFalse(service.say(other, entity, "Hello").isDone());
        verify(minds, times(2)).bind(actor);
    }

    @Test
    void pendingAndSessionBoundsDoNotEvictExistingOwners() {
        service = service(2, 1);
        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hello");
        UUID secondPlayer = UUID.randomUUID();
        UUID secondEntity = addResident(secondPlayer);
        assertEquals("dialogue_turn_capacity", service.say(secondPlayer, secondEntity, "Hello").join().reason());
        first.cancel(true);
        CompletableFuture<DialogueTurnResult> second = service.say(secondPlayer, secondEntity, "Hello");
        second.cancel(true);
        UUID thirdPlayer = UUID.randomUUID();
        UUID thirdEntity = addResident(thirdPlayer);
        assertEquals("dialogue_session_capacity", service.say(thirdPlayer, thirdEntity, "Hello").join().reason());
        service.end(player);
        assertFalse(service.say(thirdPlayer, thirdEntity, "Hello").isDone());
    }

    @Test
    void sameTargetReusesBindingAndRetainsOnlyTheNewestTwelvePublishedTurns() {
        for (int index = 0; index < 14; index++) {
            service.say(player, entity, "Question " + index);
            drain();
            complete(index, "Reply " + index);
        }
        List<LanguageModelRequest.Turn> history = requests.get(13).history();
        assertEquals(PlayerDialogueGrounding.MAX_RECENT_TURNS * 2, history.size());
        assertEquals("{\"input\":\"Question 1\"}", history.getFirst().content());
        assertEquals("{\"text\":\"Reply 12\"}", history.getLast().content());
        verify(minds).bind(actor);
        verify(minds, never()).unbind(any());
        verify(writer).remember(any(), argThat(turns -> turns.size() == ConversationMemoryWriter.MAX_TURNS
                && turns.getFirst().playerText().equals("Question 0")
                && turns.getLast().playerText().equals("Question 11")), any());
    }

    @Test
    void aReplyThatSpeaksAsSoftwareIsNeverPublishedOrRemembered() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Who are you really?");
        drain();
        complete(0, "As an AI language model, I cannot say.");

        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, turn.join().status());
        assertEquals("dialogue_reply_out_of_character", turn.join().reason());
        assertTrue(port.sent.isEmpty());

        CompletableFuture<DialogueTurnResult> echoed = service.say(player, entity, "What is JSON?");
        drain();
        complete(1, "JSON? I never heard that word.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, echoed.join().status(),
                "Repeating the player's own odd word is in character.");
        service.end(player);
        verify(writer).remember(any(), eq(List.of(echoed.join().receipt().orElseThrow())), any());
    }

    @Test
    void cancelledRecallAndGenerationSuppressAllLatePublication() {
        Deferred<List<ActorMemoryEntry>> recalled = new Deferred<>();
        when(minds.recall(any(), anyInt(), any())).thenReturn(recalled);
        CompletableFuture<DialogueTurnResult> beforeRecall = service.say(player, entity, "Hi");
        beforeRecall.cancel(true);
        assertEquals(1, recalled.cancellations);
        recalled.complete(List.of());
        drain();
        assertTrue(requests.isEmpty());
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        Deferred<LanguageModelResult> generated = new Deferred<>();
        doAnswer(call -> {
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, residents.get(prompt.binding().actorId())));
            return generated;
        }).when(minds).generateDialogue(any(), any());
        CompletableFuture<DialogueTurnResult> afterRecall = service.say(player, entity, "Again");
        drain();
        afterRecall.cancel(true);
        assertEquals(1, generated.cancellations);
        generated.complete(LanguageModelResult.completed(requests.getFirst(), "Too late."));
        drain();
        assertTrue(port.sent.isEmpty());
        verify(minds, never()).unbind(any());
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void endAndCloseCancelOwnedWorkAndNewSessionsUseFreshTokens() {
        CompletableFuture<DialogueTurnResult> old = service.say(player, entity, "Hi");
        drain();
        service.end(player);
        assertTrue(generations.getFirst().isCancelled());
        assertEquals(DialogueTurnResult.Status.CANCELLED, old.join().status());
        CompletableFuture<DialogueTurnResult> current = service.say(player, entity, "Again");
        service.close();
        service.close();
        assertEquals(DialogueTurnResult.Status.CANCELLED, current.join().status());
        assertEquals("dialogue_closed", service.say(player, entity, "Again").join().reason());
        drain();
        assertTrue(port.sent.isEmpty());
        verify(minds, times(2)).unbind(any());
        verify(minds, never()).close();
        verifyNoInteractions(writer);
    }

    @Test
    void closeStillRetiresOtherSessionsWhenOneMindCleanupThrows() {
        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hello");
        UUID secondPlayer = UUID.randomUUID();
        CompletableFuture<DialogueTurnResult> second = service.say(secondPlayer, addResident(secondPlayer), "Hi");
        doThrow(new IllegalStateException("provider cleanup")).when(minds).unbind(any());

        assertThrows(IllegalStateException.class, service::close);
        service.close();

        assertEquals(DialogueTurnResult.Status.CANCELLED, first.join().status());
        assertEquals(DialogueTurnResult.Status.CANCELLED, second.join().status());
        verify(minds, times(2)).unbind(any());
    }

    @Test
    void changedBodyAfterRecallPreventsGeneration() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        port.targets.remove(entity);
        drain();
        assertEquals("dialogue_target_changed", turn.join().reason());
        assertTrue(requests.isEmpty());
    }

    @Test
    void replacementOrRenamedResidentBeforeReplyCannotPublish() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Your name?");
        drain();
        residents.put(actor, resident(actor, character, "Alice"));
        complete(0, "I'm Bob.");
        assertEquals("dialogue_resident_changed", turn.join().reason());
        assertTrue(port.sent.isEmpty());
        residents.put(actor, resident(actor, UUID.randomUUID(), "Bob"));
        assertEquals("dialogue_resident_changed", service.say(player, entity, "Hello").join().reason());
    }

    @Test
    void finalPortRecaptureRejectsLostProximityWithoutMemory() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        port.available = false;
        complete(0, "Hello.");
        assertEquals("dialogue_publication_rejected", turn.join().reason());
        assertTrue(port.sent.isEmpty());
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void failedRecallForeignMemoryAndMismatchedBindingNeverGenerate() {
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.failedFuture(new RuntimeException("private")));
        CompletableFuture<DialogueTurnResult> failed = service.say(player, entity, "Hi");
        drain();
        assertEquals("dialogue_recall_unavailable", failed.join().reason());
        ActorMemoryEntry foreign = new ActorMemoryEntry(actor, UUID.randomUUID(),
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, now), "Other", now);
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of(foreign)));
        CompletableFuture<DialogueTurnResult> leaked = service.say(player, entity, "Again");
        drain();
        assertEquals("dialogue_generation_unavailable", leaked.join().reason());
        assertTrue(requests.isEmpty());
        service.end(player);
        Binding incorrect = bindings.bind(actor, UUID.randomUUID());
        doReturn(ApiResult.success(incorrect)).when(minds).bind(actor);
        assertEquals("dialogue_binding_unavailable", service.say(player, entity, "Hi").join().reason());
        verify(minds).unbind(incorrect);
    }

    @Test
    void foreignInvalidAndUnavailableModelResultsNeverPublish() {
        for (int index = 0; index < 4; index++) {
            CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
            drain();
            LanguageModelRequest request = requests.get(index);
            LanguageModelResult response = switch (index) {
                case 0 -> new LanguageModelResult(actor, UUID.randomUUID(), request.intent(),
                        LanguageModelResult.Status.COMPLETED, "Wrong turn", "");
                case 1 -> LanguageModelResult.completed(request, "x".repeat(1025));
                case 2 -> LanguageModelResult.completed(request, "first\nsecond");
                default -> LanguageModelResult.unavailable(request, "model_disabled");
            };
            generations.get(index).complete(response);
            drain();
            assertEquals(DialogueTurnResult.Status.UNAVAILABLE, turn.join().status());
        }
        assertTrue(port.sent.isEmpty());
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void aCannedBusyLineIsPublishedButNeverRemembered() {
        var transcript = new java.util.ArrayList<ai.epic.minds.runtime.review.ConversationEntry>();
        service.recordConversations(transcript::add);
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Who are you?");
        drain();
        generations.getFirst().complete(LanguageModelResult.busyFallback(requests.getFirst(),
                "I'm Bob. Give me a moment, please.", "model_busy"));
        drain();
        assertEquals(DialogueTurnResult.Status.BUSY_FALLBACK, turn.join().status());
        assertEquals("model_busy", turn.join().reason());
        assertEquals("busy_fallback", transcript.getLast().source());
        assertEquals("I'm Bob. Give me a moment, please.", transcript.getLast().text());
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void dispatchRejectionOrWrongThreadResolvesWithoutLeakingPendingTurn() {
        service = new PlayerDialogueService(minds, port, ignored -> {
            throw new RejectedExecutionException("private dispatcher details");
        }, mainThread::get, clock, new PlayerDialogueSettings(true, 8, 4, 6), writer, unheld(), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        assertEquals("dialogue_dispatch_unavailable", service.say(player, entity, "Hi").join().reason());
        assertEquals("dialogue_dispatch_unavailable", service.say(player, entity, "Again").join().reason());
        service.close();
        service = service(8, 4);
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hi");
        mainThread.set(false);
        drain();
        assertEquals("dialogue_dispatch_unavailable", turn.join().reason());
        assertTrue(requests.isEmpty());
    }

    @Test
    void aMemoryWriterThatFailsNeitherUndoesPublicationNorKeepsTheConversationOpen() {
        when(writer.remember(any(), any(), any())).thenThrow(new IllegalStateException("private storage state"));
        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hi");
        drain();
        complete(0, "Hello.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());

        service.end(player);

        verify(minds).unbind(any());
        assertFalse(service.say(player, entity, "Again").isDone(), "a new conversation opens at once");
        verify(minds, times(2)).bind(actor);
    }

    @Test
    void freshRenameReplacementActorAndBodyChangesRetireHistoryBeforeAdmission() {
        service.say(player, entity, "Original question");
        drain();
        complete(0, "Original reply.");
        UUID replacement = UUID.randomUUID();
        UUID rebound = UUID.randomUUID();
        UUID body = UUID.randomUUID();
        List<DialogueTarget> changes = List.of(
                new DialogueTarget(actor, character, entity, player, "Sam", "Alice"),
                new DialogueTarget(actor, replacement, entity, player, "Sam", "Alice"),
                new DialogueTarget(rebound, replacement, entity, player, "Sam", "Alice"),
                new DialogueTarget(rebound, replacement, body, player, "Sam", "Alice"));
        for (int index = 0; index < changes.size(); index++) {
            DialogueTarget target = changes.get(index);
            port.targets.clear();
            port.targets.put(target.entityId(), target);
            residents.put(target.actorId(), resident(target.actorId(), target.characterId(), target.residentName()));
            assertFalse(service.say(player, target.entityId(), "Hello again").isDone());
            drain();
            assertTrue(requests.get(index + 1).history().isEmpty());
            complete(index + 1, "Hello again.");
        }
        verify(minds, times(4)).unbind(any());
        verify(minds, times(5)).bind(any());
    }

    @Test
    void transientCaptureRetainsSessionButInvalidatedTokenReleasesReservation() {
        service.say(player, entity, "Hi").cancel(true);
        port.available = false;
        assertEquals("dialogue_target_unavailable", service.say(player, entity, "Hi").join().reason());
        port.available = true;
        doReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "provider_unavailable", "Not available."))
                .when(minds).captureResident(any());
        assertEquals("dialogue_resident_changed", service.say(player, entity, "Hi").join().reason());
        verify(minds, never()).unbind(any());
        verify(minds).bind(actor);
        bindings.bind(actor, character); // An external lifecycle owner invalidates the session token.
        assertEquals("dialogue_resident_changed", service.say(player, entity, "Hi").join().reason());
        verify(minds).unbind(any());
        doReturn(ApiResult.success(resident(actor, character, "Bob"))).when(minds).captureResident(any());
        assertFalse(service.say(UUID.randomUUID(), entity, "Hi").isDone());
    }

    @Test
    void aSpendCapRefusesTheTurnBeforeAnyRecallAndEndsTheOpenConversation() {
        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hello");
        drain();
        complete(0, "Hello.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());
        when(minds.spendRefusal(player, actor)).thenReturn(Optional.of("spend_player_day"));

        DialogueTurnResult refused = service.say(player, entity, "More").join();

        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, refused.status());
        assertEquals("spend_player_day", refused.reason());
        verify(minds, times(1)).recall(any(), anyInt(), any());
        verify(minds, times(1)).unbind(any());
        assertEquals(1, requests.size(), "Nothing is generated for a capped player.");
    }

    @Test
    void aCapThatCannotBeReadRefusesNothingAndAdmissionStillDecides() {
        when(minds.spendRefusal(player, actor)).thenThrow(new IllegalStateException("budget unavailable"));

        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        complete(0, "Hello.");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
    }

    @Test
    void providerAndCapCodesReachTheOutcomeWhileOtherReasonsStayGeneric() {
        for (String[] reasonAndOutcome : new String[][] {{"model_authentication_failed", "model_authentication_failed"},
                {"spend_actor_rate", "spend_actor_rate"},
                {"Generation capacity is exhausted.", "dialogue_generation_unavailable"},
                {"dialogue_spoofed", "dialogue_generation_unavailable"}}) {
            int index = generations.size();
            CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
            drain();
            generations.get(index).complete(LanguageModelResult.unavailable(requests.get(index), reasonAndOutcome[0]));
            drain();

            assertEquals(DialogueTurnResult.Status.UNAVAILABLE, turn.join().status());
            assertEquals(reasonAndOutcome[1], turn.join().reason());
        }
        assertTrue(port.sent.isEmpty());
    }

    /** Refuses cancellation while recording it, so tests can deliver late async completions. */
    private static final class Deferred<T> extends CompletableFuture<T> {
        private int cancellations;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancellations++;
            return false;
        }
    }
}
