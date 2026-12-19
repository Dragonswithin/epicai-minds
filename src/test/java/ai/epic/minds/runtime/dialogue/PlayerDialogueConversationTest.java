package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.dialogue.PlayerDialoguePort.Presence;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Result;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Status;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Proves a conversation's hold lasts exactly as long as the conversation.
 *
 * <p>{@link ExpiringPort} keeps a tick clock advanced only by {@link #seconds} and models Villagers'
 * contract: a request expires after its {@code maxTicks} and a repeat renews it. So a hold that
 * lapses in a long talk fails the test instead of passing on a count. It also covers a hold that is
 * granted before the resident has stopped: the opening line waits, tells the player, gives up, or
 * is answered from afar. Two more tests ride on the same fixtures because each needs whole
 * turns: a character's sheet, and a village's name, are asked for at the first turn without
 * holding it up and stand in the prompt from the next. Mocked mind and memory owners
 * and manually drained callbacks keep this free of Paper, threads, sockets and a database; this is
 * the consumer's logic, not proof of a live resident standing still.
 */
final class PlayerDialogueConversationTest {
    private static final int SECOND = PlayerDialogueService.SWEEP_PERIOD_TICKS;

    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final UUID player = UUID.randomUUID();
    private final ExpiringPort villagers = new ExpiringPort(main, player);
    private final FakeDialoguePort port = new FakeDialoguePort();
    private final List<String> notices = new ArrayList<>();
    private final List<String> endedWith = new ArrayList<>();
    private final List<String> logs = new ArrayList<>();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final Map<UUID, VillagerMindContext> residents = new HashMap<>();
    private boolean villagersPresent = true;
    private PlayerDialogueService service;

    @BeforeEach
    void openableConversation() {
        port.targets.put(entity, new DialogueTarget(actor, character, entity, player, "Sam", "Bob"));
        residents.put(actor, resident(actor, character));
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(
                call.getArgument(0), residents.get(call.<UUID>getArgument(0)).characterId())));
        when(minds.captureResident(any())).thenAnswer(call -> {
            assertTrue(main.get());
            return ApiResult.success(residents.get(call.<Binding>getArgument(0).actorId()));
        });
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, residents.get(prompt.binding().actorId())));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        service = service(300);
    }

    @Test
    void aNineMinuteTalkKeepsTheHoldAliveAcrossManyRequestLengths() {
        turn("Hello");
        assertEquals(1, villagers.requests);
        for (int minute = 0; minute < 9; minute++) {
            seconds(60);
            turn("Still there?");
        }

        assertTrue(villagers.ticks > 5 * 60 * 20, "past five minutes");
        assertTrue(villagers.ticks / ConversationHolds.RENEW_TICKS <= villagers.requests);
        assertEquals(1, villagers.holdsGranted);
        assertTrue(villagers.active());
        assertTrue(villagers.released.isEmpty());
        assertTrue(notices.isEmpty());
    }

    @Test
    void holdRenewsThroughAReplyThatTakesLongerThanARequestAndTheIdleTimeout() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        seconds(360);

        assertTrue(villagers.active());
        assertFalse(turn.isDone());
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello, Sam."));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertTrue(villagers.active());
    }

    @Test
    void holdRenewsWhileThePlayerTypesLongerThanFiveMinutesUntilTheTalksWholeLength() {
        service = service(1_800);
        turn("Hello");
        seconds(590);

        assertTrue(villagers.active());
        assertTrue(villagers.released.isEmpty());
        seconds(10);
        assertEquals(1, villagers.released.size(), "a talk runs ten minutes in all (dialogue.max-talk-minutes)");
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void idleTimeoutReleasesAndIsCountedFromTheLastReply() {
        turn("Hello");
        seconds(299);
        assertTrue(villagers.released.isEmpty());

        seconds(1);

        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty(), notices.toString());
        verify(minds).unbind(any());
    }

    @Test
    void goodbyeGetsItsReplyThenEndsTheConversationAndHasItRemembered() {
        CompletableFuture<DialogueTurnResult> goodbye = turn("Thanks, goodbye Bob!");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, goodbye.join().status());
        assertEquals(List.of("Reply."), port.sent);
        assertEquals(1, villagers.released.size());
        verify(minds).unbind(any());
        verify(writer).remember(any(), eq(List.of(goodbye.join().receipt().orElseThrow())), any());

        port.presence = Presence.OUT_OF_RANGE;
        seconds(5);

        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty(), "a talk that ended with a goodbye is not ended again for distance");
        assertEquals(List.of("Bob"), endedWith, "the resident's goodbye is marked as the end of the talk, once");
    }

    @Test
    void goodbyeWhoseReplyFailsStillEndsTheConversation() {
        CompletableFuture<DialogueTurnResult> goodbye = service.say(player, entity, "bye");
        drain();
        generations.getFirst().completeExceptionally(new IllegalStateException("private"));
        drain();

        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, goodbye.join().status());
        assertEquals(1, villagers.released.size());
        verify(minds).unbind(any());
    }

    @Test
    void speakingAgainAfterGoodbyeOpensANewConversationWithAFreshHold() {
        turn("bye");
        assertEquals(1, villagers.released.size());

        turn("Actually, one more thing");

        assertTrue(villagers.active());
        assertEquals(2, villagers.holdsGranted);
        verify(minds, times(2)).bind(actor);
        assertTrue(requests.get(1).history().isEmpty(), "the talk that ended is recalled from memory, not replayed");
    }

    @Test
    void anOpenConversationNamesItsResidentUntilGoodbyeOrEnd() {
        assertEquals(Optional.empty(), service.partner(player));

        turn("Hello");
        assertEquals(Optional.of(entity), service.partner(player));
        assertEquals(Optional.empty(), service.partner(UUID.randomUUID()));

        turn("bye");
        assertEquals(Optional.empty(), service.partner(player), "after a goodbye the next line needs a fresh aim");

        turn("Actually, one more thing");
        assertEquals(Optional.of(entity), service.partner(player));
        service.end(player);
        assertEquals(Optional.empty(), service.partner(player));
    }

    @Test
    void sightOpensAConversationAndPresenceKeepsIt() {
        port.residentSeesPlayer = false;
        assertEquals("dialogue_target_unavailable", service.say(player, entity, "Hello").join().reason());

        port.residentSeesPlayer = true;
        turn("Hello");
        port.residentSeesPlayer = false;
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("Are you still there?").join().status(),
                "a resident who stepped out of view still answers");

        turn("bye");
        assertEquals("dialogue_target_unavailable", service.say(player, entity, "One more thing").join().reason(),
                "after a goodbye the resident must see the player again");
    }

    @Test
    void endingTheTalkReleases() {
        turn("Hello");

        service.end(player);

        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty());
        assertTrue(endedWith.isEmpty(), "a player who quits is not shown that the talk ended");
    }

    @Test
    void theResidentLeavingAStationaryPlayerDoesNotSendThePlayerWalkAwayNotice() {
        port.residentWithinPreviousPlayer = false;
        turn("Hello");
        port.presence = Presence.OUT_OF_RANGE;
        seconds(3);
        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty());
        assertTrue(service.partner(player).isEmpty());
    }

    @Test
    void walkingOutOfRangeBetweenTurnsEndsTheTalk() {
        turn("Hello");
        port.presence = Presence.OUT_OF_RANGE;

        seconds(3);

        assertEquals(1, villagers.released.size());
        assertEquals(List.of("You and Bob are too far apart now, so the conversation has ended."), notices);
        assertEquals(List.of("Bob"), endedWith, "walking away also shows the unmistakable end of the talk");
    }

    @Test
    void aReplyAlreadyAskedForIsWaitedForAndDeliveredBeforeTheTalkEndsOutOfRange() {
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        port.presence = Presence.OUT_OF_RANGE;

        seconds(3);

        assertFalse(turn.isDone(), "the request is paid for, so its reply is waited for");
        assertFalse(generations.getFirst().isCancelled());
        assertTrue(villagers.active());
        assertTrue(notices.isEmpty());
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Hello, Sam."));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("Hello, Sam."), port.sent);

        seconds(1);

        assertEquals(1, villagers.released.size());
        assertEquals(List.of("You and Bob are too far apart now, so the conversation has ended."), notices);
    }

    @Test
    void aResidentBusyWithWorkThatWillNotStopIsNotTalkedToAndNoModelIsAsked() {
        villagers.refusal = Result.refused(Status.BUSY, "resident_busy");

        DialogueTurnResult refused = service.say(player, entity, "Hello").join();

        assertEquals("dialogue_resident_busy", refused.reason());
        assertTrue(generations.isEmpty());
        verify(minds, never()).recall(any(), anyInt(), any());
        verify(minds).unbind(any());
        assertEquals(Optional.empty(), service.partner(player));
        assertTrue(notices.isEmpty(), "the command's own status line explains the refusal");

        villagers.refusal = null;
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("Hello again").join().status());
        assertTrue(villagers.active());
    }

    @Test
    void anOpeningLineWaitsUntilTheResidentHasStoppedAndAsksNoModelMeanwhile() {
        villagers.standing = Standing.pending("finishing_chest_trip");
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        seconds(5);

        assertFalse(turn.isDone());
        assertTrue(generations.isEmpty());
        verify(minds, never()).recall(any(), anyInt(), any());
        assertTrue(notices.isEmpty());
        assertTrue(villagers.active(), "the hold is kept while it waits");

        seconds(5);
        assertTrue(notices.isEmpty(), notices.toString());

        villagers.standing = Standing.EFFECTIVE;
        seconds(1);
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Sorry to keep you."));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of("Sorry to keep you."), port.sent);
    }

    @Test
    void aResidentThatNeverComesFreeEndsTheTurnWithNothingAskedOfAModel() {
        villagers.standing = Standing.pending("finishing_craft");
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();

        seconds(HoldWait.GIVE_UP_TICKS / SECOND);

        assertEquals("dialogue_resident_busy", turn.join().reason());
        assertTrue(generations.isEmpty());
        verify(minds, never()).recall(any(), anyInt(), any());
        assertEquals(1, villagers.released.size());
        assertEquals(Optional.empty(), service.partner(player));
    }

    @Test
    void aTurnThatWaitedIsAnsweredFromAfarAndThePlayerGetsTimeToWalkOver() {
        villagers.standing = Standing.pending("finishing_pickup");
        CompletableFuture<DialogueTurnResult> turn = service.say(player, entity, "Hello");
        drain();
        seconds(3);
        villagers.standing = Standing.EFFECTIVE;
        port.withinTalkingDistance = false; // Its work carried it eight blocks on before it could stop.
        port.presence = Presence.OUT_OF_RANGE;

        seconds(1);
        drain();
        assertEquals(1, generations.size(), "it heard the line, so the turn is admitted within hearing");
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Over here!"));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());

        seconds(PlayerDialogueService.APPROACH_GRACE_TICKS / SECOND);
        assertTrue(villagers.active(), "the player has time to walk over");
        assertTrue(notices.isEmpty());
        seconds(1);
        assertEquals(List.of("You and Bob are too far apart now, so the conversation has ended."), notices);
    }

    @Test
    void aResidentBeingStoppedInBedOnDutyOrFleeingAnswersAtOnceAndAFurtherLineNeverWaits() {
        for (String code : List.of("stopping", "in_bed", "on_duty", "reflex")) {
            villagers.standing = Standing.pending(code);
            assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("Hello").join().status(), code);
            service.end(player);
        }

        villagers.standing = Standing.EFFECTIVE;
        turn("Hello");
        villagers.standing = Standing.pending("finishing_craft");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("And what are you making?").join().status(),
                "only a conversation's opening line waits for the resident");
    }

    @Test
    void aCharactersSheetIsAskedForAtTheFirstTurnAndStandsInTheRoleTextFromTheNext() {
        ai.epic.minds.memory.PersonaSheet sheet = new ai.epic.minds.memory.PersonaSheet("You talk slowly and dryly.",
                List.of("fresh bread"), List.of("mud"), "You fear a raid.", "You wish for a second field.",
                "You find it honest work.", "You think them good folk.", "You were born here.");
        CharacterSheets sheets = new CharacterSheets(
                id -> CompletableFuture.completedFuture(Optional.of(sheet)),
                limit -> CompletableFuture.completedFuture(Map.of()), (id, written) -> CompletableFuture.completedFuture(true),
                request -> CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, "unused")),
                callbacks::add, main::get, () -> 0L, logs::add);
        ConversationHolds holds = new ConversationHolds(() -> Optional.of(villagers), main::get, callbacks::add, line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(Instant.parse("2026-11-01T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300), writer, holds, ConversationActions.none(),
                new TurnKnowledge(VillageKnowledge.none(), sheets, true, line -> { }), line -> { });

        turn("Hello");
        assertFalse(requests.getFirst().instruction().contains("How you talk"), "the first turn does not wait for it");
        turn("And who are you?");

        assertTrue(requests.get(1).instruction().contains("- How you talk: You talk slowly and dryly."));
        assertEquals(1, logs.stream().filter(line -> line.startsWith("Character sheet: outcome=read")).count());
    }

    @Test
    void aStoredSheetReadAtStartStandsInTheRoleTextOfTheFirstTurnAfterIt() {
        ai.epic.minds.memory.PersonaSheet sheet = new ai.epic.minds.memory.PersonaSheet("You talk slowly and dryly.",
                List.of("fresh bread"), List.of("mud"), "You fear a raid.", "You wish for a second field.",
                "You find it honest work.", "You think them good folk.", "You were born here.");
        CharacterSheets sheets = new CharacterSheets(
                id -> new CompletableFuture<>(), // The character's own read never answers: only the start's does.
                limit -> CompletableFuture.completedFuture(Map.of(character, sheet)),
                (id, written) -> CompletableFuture.completedFuture(true),
                request -> CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, "unused")),
                callbacks::add, main::get, () -> 0L, logs::add);
        sheets.preload();
        drain();
        ConversationHolds holds = new ConversationHolds(() -> Optional.of(villagers), main::get, callbacks::add, line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(Instant.parse("2026-11-01T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300), writer, holds, ConversationActions.none(),
                new TurnKnowledge(VillageKnowledge.none(), sheets, true, line -> { }), line -> { });

        turn("Hello");

        assertTrue(requests.getFirst().instruction().contains("- How you talk: You talk slowly and dryly."),
                "the first line after start carries the stored sheet");
        assertTrue(logs.contains("Character sheets: outcome=preloaded count=1"));
    }

    @Test
    void aVillageWithoutANameIsNamedAtTheFirstTurnAndItsPeopleKnowTheNameFromTheNext() {
        String[] name = new String[1];
        VillageNamePort owner = new VillageNamePort() {
            @Override
            public Optional<Facts> describe(UUID actorId) {
                return Optional.of(new Facts("home", Optional.ofNullable(name[0]), "minecraft:taiga", 20, 9,
                        Map.of("farmer", 3), Optional.of(6), true, false, false, true, Optional.empty(), List.of()));
            }

            @Override
            public Optional<String> store(String villageKey, String written) {
                name[0] = written;
                return Optional.of(written);
            }
        };
        List<LanguageModelRequest> namings = new ArrayList<>();
        VillageNames names = new VillageNames(() -> Optional.of(owner), request -> {
            namings.add(request);
            return CompletableFuture.completedFuture(LanguageModelResult.completed(request, "Pinewatch"));
        }, callbacks::add, main::get, () -> 0L, logs::add);
        UUID world = UUID.randomUUID();
        VillageKnowledge village = new VillageKnowledge(
                () -> Optional.of(id -> Optional.of(new VillagePlacesPort.Village(world, 0, 64, 0, 48, 24, false, List.of(),
                        Optional.ofNullable(name[0]), Optional.empty()))),
                id -> Optional.of(new WorldPosition(world, "minecraft:overworld", 0, 64, 0, 0f, 0f)));
        ConversationHolds holds = new ConversationHolds(() -> Optional.of(villagers), main::get, callbacks::add, line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(Instant.parse("2026-11-01T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300), writer, holds, ConversationActions.none(),
                new TurnKnowledge(village, CharacterSheets.none(), names, true, line -> { }), line -> { });

        turn("Hello");
        assertFalse(requests.getFirst().context().contains("Pinewatch"), "the first turn does not wait for the name");
        turn("What is this place called?");

        assertEquals(1, namings.size(), "a village is named once");
        assertEquals(LanguageModelRequest.Intent.VILLAGE_NAME, namings.getFirst().intent());
        assertTrue(requests.get(1).setting().contains("\"your_village\":{\"name\":\"Pinewatch\""));
        assertEquals(1, logs.stream().filter(line -> line.startsWith("Village name: outcome=written")).count());
    }

    @Test
    void aResidentThatWalkedOffBusyAfterAGoodbyeIsNotTalkedToAgain() {
        turn("bye");
        villagers.refusal = Result.refused(Status.BUSY, "resident_busy");

        assertEquals("dialogue_resident_busy", service.say(player, entity, "One more thing").join().reason());

        assertEquals(1, generations.size());
        assertEquals(Optional.empty(), service.partner(player));
        verify(minds, times(2)).unbind(any()); // The goodbye's binding, and the one taken for the refused talk.
    }

    @Test
    void disconnectingReleasesWithoutANotice() {
        turn("Hello");
        port.presence = Presence.PLAYER_GONE;

        seconds(1);

        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty());
    }

    @Test
    void residentBodyGoneReleases() {
        turn("Hello");
        port.presence = Presence.RESIDENT_GONE;

        seconds(1);

        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void replacementCharacterInTheActorSlotReleasesAtTheNextRenewal() {
        turn("Hello");
        int before = villagers.requests;
        doAnswer(call -> {
            bindings.unbind(call.getArgument(0));
            return ApiResult.failure(ApiOutcome.CONFLICT, "villagers_character_changed", "Replaced.");
        }).when(minds).captureResident(any());

        seconds(ConversationHolds.RENEW_TICKS / SECOND);

        assertEquals(before, villagers.requests);
        assertEquals(1, villagers.released.size());
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void pluginDisableReleases() {
        turn("Hello");

        service.close();

        assertEquals(1, villagers.released.size());
        seconds(30);
        assertEquals(1, villagers.released.size());
    }

    @Test
    void switchingResidentReleasesTheOldHoldAndTakesTheNewOne() {
        turn("Hello");
        UUID nextActor = UUID.randomUUID();
        UUID nextCharacter = UUID.randomUUID();
        UUID nextEntity = UUID.randomUUID();
        port.targets.put(nextEntity, new DialogueTarget(nextActor, nextCharacter, nextEntity, player, "Sam", "Mara"));
        residents.put(nextActor, resident(nextActor, nextCharacter));

        service.say(player, nextEntity, "Hello Mara");

        assertEquals(1, villagers.released.size());
        assertEquals(nextActor, villagers.lastActor);
    }

    @Test
    void transientUnknownEvidenceEndsNothing() {
        turn("Hello");
        port.presence = Presence.UNKNOWN;
        doReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable", "Unavailable."))
                .when(minds).captureResident(any());

        seconds(60);

        assertTrue(villagers.active());
        assertTrue(villagers.released.isEmpty());
    }

    @Test
    void anotherPluginsHoldLeavesTheTalkRunningAndIsReportedOnce() {
        villagers.refusal = Result.refused(Status.CONFLICT, "resident_engaged");

        CompletableFuture<DialogueTurnResult> first = turn("Hello");
        seconds(60);
        CompletableFuture<DialogueTurnResult> second = turn("Are you listening?");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());
        assertEquals(DialogueTurnResult.Status.PUBLISHED, second.join().status());
        assertTrue(notices.isEmpty(), notices.toString());
        assertEquals(1, logs.size());

        villagers.refusal = null;
        seconds(ConversationHolds.RENEW_TICKS / SECOND);

        assertTrue(villagers.active());
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void unobservedOrUnavailableResidentsAlsoTalkUnheld() {
        for (Status status : List.of(Status.NOT_FOUND, Status.UNAVAILABLE)) {
            villagers.refusal = Result.refused(status, "refused");
            notices.clear();

            assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("Hello").join().status());

            assertTrue(notices.isEmpty(), notices.toString());
            service.end(player);
        }
    }

    @Test
    void absentVillagersRequestsNothingReportsNothingAndStillAnswers() {
        villagersPresent = false;

        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn("Hello").join().status());
        seconds(60);
        service.end(player);

        assertEquals(0, villagers.requests);
        assertTrue(villagers.released.isEmpty());
        assertTrue(notices.isEmpty());
        assertTrue(logs.isEmpty());
    }

    @Test
    void lateCancellationOffTheServerThreadReleasesOnlyOnTheServerThread() {
        CompletableFuture<DialogueTurnResult> goodbye = service.say(player, entity, "bye");
        drain();
        main.set(false);

        goodbye.cancel(true);

        assertTrue(villagers.released.isEmpty());
        main.set(true);
        drain();
        assertEquals(1, villagers.released.size());
    }

    @Test
    void sweepOffTheServerThreadOrWhenDisabledTouchesNothing() {
        turn("Hello");
        int requests = villagers.requests;
        int presenceReads = port.presenceReads;
        main.set(false);

        service.sweep();

        assertEquals(requests, villagers.requests);
        assertEquals(presenceReads, port.presenceReads);
    }

    private PlayerDialogueService service(int idleSeconds) {
        ConversationHolds holds = new ConversationHolds(
                () -> villagersPresent ? Optional.of(villagers) : Optional.empty(), main::get, callbacks::add, logs::add);
        return new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(Instant.parse("2026-11-01T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, idleSeconds), writer, holds, ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    private CompletableFuture<DialogueTurnResult> turn(String input) {
        int index = generations.size();
        CompletableFuture<DialogueTurnResult> result = service.say(player, entity, input);
        drain();
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index), "Reply."));
        drain();
        return result;
    }

    /** Advances the shared tick clock one sweep at a time, as the plugin's timer does. */
    private void seconds(int seconds) {
        for (int index = 0; index < seconds; index++) {
            villagers.ticks += SECOND;
            service.sweep();
            villagers.requireHoldUnbroken();
        }
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    private static VillagerMindContext resident(UUID actor, UUID character) {
        return new VillagerMindContext(actor, character, "Bob", "farmer", "male", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    }

    /** Fixed participants, and the sight and presence the test sets; publication always succeeds. */
    private final class FakeDialoguePort implements PlayerDialoguePort {
        private final Map<UUID, DialogueTarget> targets = new HashMap<>();
        private final List<String> sent = new ArrayList<>();
        private Presence presence = Presence.PRESENT;
        private boolean residentSeesPlayer = true;
        private boolean withinTalkingDistance = true;
        private int presenceReads;

        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
            assertTrue(main.get());
            return residentSeesPlayer ? ApiResult.success(targets.get(entityId))
                    : ApiResult.failure(ApiOutcome.UNAVAILABLE, "player_dialogue_target_unreachable", "Unseen.");
        }

        @Override
        public ApiResult<DialogueTarget> captureOpen(UUID playerId, UUID entityId) {
            assertTrue(main.get());
            return withinTalkingDistance ? ApiResult.success(targets.get(entityId))
                    : ApiResult.failure(ApiOutcome.UNAVAILABLE, "player_dialogue_target_unreachable", "Too far.");
        }

        @Override
        public ApiResult<DialogueTarget> captureHeard(UUID playerId, UUID entityId) {
            assertTrue(main.get());
            return ApiResult.success(targets.get(entityId));
        }

        @Override
        public boolean publish(DialogueTarget expected, String text) {
            assertTrue(main.get());
            sent.add(text);
            return true;
        }

        boolean residentWithinPreviousPlayer = true;

        @Override
        public Optional<ai.epic.core.api.WorldPosition> playerPosition(UUID id) {
            return Optional.of(new ai.epic.core.api.WorldPosition(player, "minecraft:overworld", 0, 64, 0, 0, 0));
        }

        @Override
        public boolean residentWithin(DialogueTarget target, ai.epic.core.api.WorldPosition previousPlayer) {
            return residentWithinPreviousPlayer;
        }

        @Override
        public Presence presence(DialogueTarget target) {
            assertTrue(main.get());
            presenceReads++;
            return presence;
        }

        @Override
        public void notice(UUID playerId, String text) {
            notices.add(text);
        }

        @Override
        public void chatEnded(DialogueTarget target) {
            endedWith.add(target.residentName());
        }
    }
}
