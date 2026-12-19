package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.minds.runtime.village.VoicedEncounter;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Proves that several players can talk with one resident at once.
 *
 * <p>Two players, Ann and Ben, join the same resident, with a limit of two for each resident. The
 * checks follow what they share and what stays each one's own: one character binding and one
 * hold, which turns to whoever is being answered; one line answered at a time, a second said
 * meanwhile waiting its turn and then answered with the first in view and marked as the other
 * player's; each line and reply shown to the other as a listener; each player's turns remembered
 * as that player's; and a player who leaves taking only their own part, the conversation ending
 * with the last. Mocked mind and memory owners and manually drained callbacks keep this free of
 * Paper, threads and a database.
 */
final class PlayerDialogueGatheringTest {
    private final UUID ann = UUID.fromString("00000000-0000-4000-8000-0000000000a1");
    private final UUID ben = UUID.fromString("00000000-0000-4000-8000-0000000000b2");
    private final UUID cal = UUID.fromString("00000000-0000-4000-8000-0000000000c3");
    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private final Shown port = new Shown();
    private final Holds villagers = new Holds();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male",
            "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    private PlayerDialogueService service;

    @BeforeEach
    void aResidentTwoMayTalkWith() {
        VillagerMindContext iris = new VillagerMindContext(secondActor, secondCharacter, "Iris", "farmer", "female",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        when(minds.bind(any())).thenAnswer(call -> {
            UUID addressed = call.getArgument(0);
            return ApiResult.success(bindings.bind(addressed, addressed.equals(secondActor) ? secondCharacter : character));
        });
        when(minds.captureResident(any())).thenAnswer(call -> ApiResult.success(
                call.<Binding>getArgument(0).actorId().equals(secondActor) ? iris : resident));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.<Binding>getArgument(0)));
        when(minds.spendRefusal(any(), any())).thenReturn(Optional.empty());
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, prompt.binding().actorId().equals(secondActor) ? iris : resident));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        ConversationHolds holds = new ConversationHolds(() -> Optional.of(villagers), () -> true, callbacks::add, line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, () -> true,
                Clock.fixed(Instant.parse("2026-11-10T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300, true, true, 12.0, 2), writer, holds, ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    private final UUID secondActor = UUID.randomUUID();
    private final UUID secondCharacter = UUID.randomUUID();
    private final UUID secondBody = UUID.randomUUID();
    private final ResidentEncounterPort.Encounter original = new ResidentEncounterPort.Encounter(UUID.randomUUID(), actor,
            character, secondActor, secondCharacter, ResidentEncounterPort.Cause.PASSING, 300);
    private final VoicedEncounter meeting = new VoicedEncounter(original, "Bob", "Iris",
            Map.of(ann, "Bob: We were repairing the bridge."));
    private final ResidentEncounterPort.Participation groupOwner = mock(ResidentEncounterPort.Participation.class);
    private final List<UUID> takenOver = new ArrayList<>();

    private ResidentEncounterPort.Join token(UUID player) {
        return new ResidentEncounterPort.Join(UUID.randomUUID(), player, original.id(), actor, character, secondActor, secondCharacter);
    }

    private void installVoicedEncounter() {
        service.encounterConversations(new EncounterConversations(() -> Optional.of(groupOwner),
                (a, c) -> takenOver.isEmpty() && meeting.companion(a, c).isPresent() ? Optional.of(meeting) : Optional.empty(),
                takenOver::add));
    }

    @Test
    void joinedEncounterUsesOneClickOneVoiceAndKeepsItsOriginalTokenWhenThePlayerSelectsTheCompanion() {
        installVoicedEncounter();
        var lease = token(ann);
        when(groupOwner.join(original, actor, ann, ConversationHolds.REQUEST_TICKS)).thenReturn(Optional.of(lease));
        when(groupOwner.joined(eq(lease), anyInt())).thenReturn(true);
        assertTrue(service.chatFocus(ann).isEmpty());
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        assertEquals(List.of("Chat with Bob and Iris started."), notices);
        assertTrue(requests.isEmpty());
        assertEquals(List.of(original.id()), takenOver);
        assertTrue(service.talking(secondActor));
        service.sayFromChat(service.chatFocus(ann).orElseThrow(), "What bridge?").orElseThrow();
        drain();
        assertEquals(1, requests.size());
        assertEquals(actor, requests.getFirst().actorId());
        assertTrue(requests.getFirst().context().contains("We were repairing the bridge."));
        assertTrue(requests.getFirst().context().contains("Iris"));
        answer(0, "The one at the village entrance.");
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, secondBody));
        assertEquals("Chat with Iris and Bob started.", notices.getLast());
        assertEquals(Optional.of(secondBody), service.partner(ann));
        service.sayFromChat(service.chatFocus(ann).orElseThrow(), "What do you think?").orElseThrow();
        drain();
        assertEquals(2, requests.size());
        assertEquals(secondActor, requests.getLast().actorId());
        assertFalse(requests.getLast().context().contains("The one at the village entrance."));
        answer(1, "I like the old bridge.");
        verify(groupOwner, times(1)).join(any(), any(), eq(ann), anyInt());
        assertTrue(villagers.focuses.isEmpty());
        service.end(ann);
        verify(groupOwner).leave(lease);
        assertEquals(0, villagers.released);
    }

    @Test
    void joinedEncounterProtectsUnheardWordsAndDropsDelayedRepliesAfterTheOriginalEncounterEnds() {
        installVoicedEncounter();
        var lease = token(ben);
        when(groupOwner.join(original, actor, ben, ConversationHolds.REQUEST_TICKS)).thenReturn(Optional.of(lease));
        when(groupOwner.joined(eq(lease), anyInt())).thenReturn(true);
        assertEquals(PlayerDialogueService.OPENED, service.open(ben, entity));
        var outcome = service.sayFromChat(service.chatFocus(ben).orElseThrow(), "What are we discussing?").orElseThrow();
        drain();
        assertTrue(requests.getFirst().context().contains("Iris"));
        assertFalse(requests.getFirst().context().contains("repairing the bridge"));
        assertTrue(service.chatFocus(ann).isEmpty());
        when(groupOwner.joined(lease, 0)).thenReturn(false);
        answer(0, "A reply that arrived too late.");
        assertEquals(DialogueTurnResult.Status.CANCELLED, outcome.join().status());
        assertTrue(port.sent.isEmpty());
        assertTrue(service.chatFocus(ben).isEmpty());
        verify(groupOwner).leave(lease);
    }

    @Test
    void joinedEncounterKeepsTheSilentMinuteAndReleasesOnlyThatPlayersMembership() {
        installVoicedEncounter();
        var lease = token(ann);
        when(groupOwner.join(original, actor, ann, ConversationHolds.REQUEST_TICKS)).thenReturn(Optional.of(lease));
        when(groupOwner.joined(eq(lease), anyInt())).thenReturn(true);
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        for (int tick = 20; tick < PlayerDialogueService.OPENING_IDLE_TICKS; tick += 20) { service.sweep(); }
        assertTrue(service.chatFocus(ann).isPresent());
        service.sweep();
        assertTrue(service.chatFocus(ann).isEmpty());
        verify(groupOwner).leave(lease);
        assertTrue(requests.isEmpty());
        assertEquals(List.of("Chat with Bob and Iris started."), notices);
        assertTrue(villagers.focuses.isEmpty());
    }

    @Test
    void joinedEncounterSharesPrivateWordsAcrossChosenVoicesOnlyWithAnotherJoinedPlayer() {
        installVoicedEncounter();
        var first = token(ann);
        var second = token(ben);
        when(groupOwner.join(original, actor, ann, 1200)).thenReturn(Optional.of(first));
        when(groupOwner.join(original, secondActor, ben, 1200)).thenReturn(Optional.of(second));
        when(groupOwner.joined(eq(first), anyInt())).thenReturn(true);
        when(groupOwner.joined(eq(second), anyInt())).thenReturn(true);
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        assertEquals(PlayerDialogueService.OPENED, service.open(ben, secondBody));
        assertTrue(service.chatFocus(cal).isEmpty());
        service.sayFromChat(service.chatFocus(ann).orElseThrow(), "When can we cross?").orElseThrow();
        drain();
        assertEquals(java.util.Set.of(ann, ben), port.saidParticipants.getLast());
        assertEquals(1, requests.size());
        service.end(ben);
        answer(0, "At dawn.");
        assertEquals(java.util.Set.of(ann), port.sentParticipants.getLast());
        verify(groupOwner).leave(second);
        verify(groupOwner, never()).leave(first);
        assertTrue(villagers.focuses.isEmpty());
    }

    @Test
    void joinedEncounterDistanceClosureKeepsThePrivateNoticeExactlyOnce() {
        installVoicedEncounter();
        var lease = token(ann);
        when(groupOwner.join(original, actor, ann, 1200)).thenReturn(Optional.of(lease));
        when(groupOwner.joined(eq(lease), anyInt())).thenReturn(true);
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        port.presence = PlayerDialoguePort.Presence.OUT_OF_RANGE;
        service.sweep(); service.sweep();
        assertEquals(List.of("Chat with Bob and Iris started.", "You and Bob are too far apart now, so the conversation has ended."), notices);
        assertTrue(requests.isEmpty());
        verify(groupOwner).leave(lease);
    }

    @Test
    void joinedEncounterRejectedByVillagersCannotOpenASingleResidentHoldOrClaimPrivateChat() {
        installVoicedEncounter();
        assertEquals("dialogue_encounter_ended", service.open(ann, entity));
        assertTrue(service.chatFocus(ann).isEmpty());
        assertTrue(takenOver.isEmpty());
        assertTrue(notices.isEmpty());
        assertTrue(villagers.focuses.isEmpty());
        assertTrue(requests.isEmpty());
    }

    @Test
    void aParticipantWhoLeavesWhileTheResidentIsAnsweringKeepsOnlyTheOverheadReply() {
        service.open(ann, entity); service.open(ben, entity);
        var turn = service.say(ann, entity, "Good morning."); drain();
        assertEquals(java.util.Set.of(ann, ben), port.saidParticipants.getFirst());
        service.end(ben);
        answer(0, "Good morning to you.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(java.util.Set.of(ann), port.sentParticipants.getFirst());
        assertTrue(port.sentTo.getFirst().contains(ben), "the original overhead audience still includes Ben");
        service.open(ben, entity);
        service.say(ben, entity, "What did I miss?"); drain();
        assertTrue(requests.getLast().history().isEmpty(), "the private reply was never sent to Ben");

    }

    @Test
    void displaySourceEndsOnlyWhenTheFinalSharedParticipantLeaves() {
        service.open(ann, entity); service.open(ben, entity);
        service.end(ann);
        assertTrue(port.ended.isEmpty(), "The remaining participant still owns this shared conversation");
        service.end(ben);
        assertEquals(1, port.ended.size());
        assertEquals(actor, port.ended.getFirst().actorId());
        assertEquals(character, port.ended.getFirst().characterId());
        service.end(ben);
        assertEquals(1, port.ended.size(), "Retirement is not replayed");
    }

    @Test
    void twoPlayersShareOneConversationWithOneBindingAndOneHoldAndAThirdIsTurnedAwayAtTheLimit() {
        assertEquals(PlayerDialogueService.OPENED, service.open(ann, entity));
        assertEquals(PlayerDialogueService.OPENED, service.open(ben, entity));

        assertEquals(Optional.of(entity), service.partner(ann));
        assertEquals(Optional.of(entity), service.partner(ben));
        verify(minds, times(1)).bind(actor);
        assertEquals(List.of(ann), villagers.focuses, "one hold, asked for once, for the first to come");
        assertTrue(notices.isEmpty(), notices.toString());
        assertEquals("dialogue_actor_in_use", service.open(cal, entity), "two is this resident's limit");
        assertEquals("dialogue_actor_in_use", service.say(cal, entity, "Room for one more?").join().reason());
    }

    @Test
    void aSecondPlayerWhoJoinsAFirstWordsBriefHoldLengthensItToAConversations() {
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(ann, entity, FirstWords.CAME_UP));
        drain();
        assertEquals(List.of(ConversationHolds.FIRST_WORD_TICKS), villagers.ticks);
        assertTrue(service.firstWordInFlight(), "its words are still being written");

        assertEquals(PlayerDialogueService.OPENED, service.open(ben, entity));
        drain();
        assertEquals(ConversationHolds.REQUEST_TICKS, villagers.ticks.getLast(),
                "a second player's own conversation is held as any other, not for five seconds");
    }

    @Test
    void aLineSaidWhileAnotherIsBeingAnsweredWaitsItsTurnAndIsAnsweredWithTheFirstInViewAndMarked() {
        var transcript = new ArrayList<ai.epic.minds.runtime.review.ConversationEntry>();
        service.recordConversations(transcript::add);
        service.open(ann, entity);
        service.open(ben, entity);

        CompletableFuture<DialogueTurnResult> first = service.say(ann, entity, "Is the well deep?");
        drain();
        CompletableFuture<DialogueTurnResult> second = service.say(ben, entity, "Any fish in it?");
        drain();

        assertEquals(List.of(ann, ben), transcript.stream().map(row -> row.player()).toList());
        assertEquals(transcript.getFirst().conversation(), transcript.getLast().conversation());
        assertEquals(List.of("Is the well deep?", "Any fish in it?"), port.said, "each line is heard as it is said");
        assertEquals(List.of(List.of(ben), List.of(ann)), port.saidTo, "by the other, who is a listener");
        assertEquals(1, generations.size(), "one line is answered at a time");
        assertEquals("dialogue_turn_pending", service.say(ben, entity, "Hello?").join().reason(),
                "a player has one line in flight");

        answer(0, "Deep enough.");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());
        assertEquals(2, generations.size(), "then the line that waited is taken up");
        List<LanguageModelRequest.Turn> history = requests.get(1).history();
        assertEquals("{\"input\":\"Is the well deep?\",\"said_by\":\"someone else here, who has not told you their name\"}",
                history.get(0).content());
        assertEquals("{\"text\":\"Deep enough.\",\"said_to\":\"someone else here, who has not told you their name\"}",
                history.get(1).content());
        assertEquals("Any fish in it?", requests.get(1).input());
        assertTrue(requests.get(1).context().contains("\"others_nearby_can_hear_what_you_say\":true"));

        answer(1, "None I know of.");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, second.join().status());
        assertEquals(List.of("Deep enough.", "None I know of."), port.sent);
        assertEquals(List.of(ann, ben), port.sentFor);
        assertEquals(List.of(List.of(ben), List.of(ann)), port.sentTo);
        assertEquals(List.of(ann, ben), villagers.focuses, "the resident turns to whoever is being answered");
    }

    @Test
    void aPlayerWhoLeavesTakesOnlyTheirOwnPartAndTheConversationEndsWithTheLast() {
        service.open(ann, entity);
        service.open(ben, entity);
        CompletableFuture<DialogueTurnResult> asked = service.say(ann, entity, "Is the well deep?");
        drain();
        answer(0, "Deep enough.");
        PublishedDialogue annsTurn = asked.join().receipt().orElseThrow();

        service.end(ann);

        assertEquals(Optional.empty(), service.partner(ann));
        assertEquals(Optional.of(entity), service.partner(ben));
        assertTrue(service.talking(actor));
        assertEquals(0, villagers.released, "the hold is the conversation's, not the first player's");
        verify(minds, never()).unbind(any());
        assertEquals(List.of(ann, ben), villagers.focuses, "the resident turns to someone still there");
        verify(writer).remember(argThat(target -> target.playerId().equals(ann)), eq(List.of(annsTurn)), any());

        CompletableFuture<DialogueTurnResult> later = service.say(ben, entity, "And cold?");
        drain();
        assertEquals(2, requests.get(1).history().size(), "what Ann said while here is still part of the talk");
        answer(1, "Like winter.");
        PublishedDialogue bensTurn = later.join().receipt().orElseThrow();
        service.end(ben);

        assertFalse(service.talking(actor));
        assertEquals(1, villagers.released);
        verify(minds, times(1)).unbind(any());
        verify(writer).remember(argThat(target -> target.playerId().equals(ben)), eq(List.of(bensTurn)), any());
        verify(writer, times(2)).remember(any(), any(), any());
    }

    @Test
    void anOverheadOnlyBystanderWhoJoinsLaterCannotRecallTheSpeakersPrivateQuestion() {
        port.benNearby = true;
        service.open(ann, entity);
        service.say(ann, entity, "Keep this between us: my emeralds are under the old oak.");
        drain();
        answer(0, "Understood.");
        assertTrue(port.sentTo.getFirst().contains(ben), "Ben was in range of the public overhead reply");
        assertFalse(port.saidParticipants.getFirst().contains(ben), "Ben was never sent the player's private line");
        service.open(ben, entity);
        service.say(ben, entity, "What did she ask?");
        drain();
        assertTrue(requests.get(1).history().isEmpty());
        assertFalse(requests.get(1).context().contains("old oak"));
    }

    @Test
    void joiningAfterThePrivateEchoBeforeRecallDoesNotGrantHistoryEither() {
        port.benNearby = true;
        service.open(ann, entity);
        service.say(ann, entity, "My grain is under the millstone.");
        service.open(ben, entity);
        drain(); answer(0, "I'll keep that in mind.");
        assertFalse(port.saidParticipants.getFirst().contains(ben));
        assertTrue(port.sentParticipants.getFirst().contains(ben));
        service.say(ben, entity, "What did she say?");
        drain();
        assertTrue(requests.get(1).history().isEmpty());
    }

    @Test
    void whatWasSaidBeforeAPlayerCameWithinHearingIsNoPartOfTheirConversation() {
        service.open(ann, entity);
        service.say(ann, entity, "Keep this between us: my emeralds are under the old oak.");
        drain();
        answer(0, "Not a word.");

        service.open(ben, entity);
        service.say(ben, entity, "What were you two talking about?");
        drain();

        assertTrue(requests.get(1).history().isEmpty(), "Ben was not there to hear it");
        assertFalse((requests.get(1).context() + requests.get(1).history()).contains("old oak"));
        answer(1, "This and that.");

        service.say(ann, entity, "Thank you.");
        drain();
        List<LanguageModelRequest.Turn> annsView = requests.get(2).history();
        assertEquals(4, annsView.size(), "Ann spoke the first turn and heard the second");
        assertTrue(annsView.get(0).content().contains("old oak"));
        assertTrue(annsView.get(2).content().contains("said_by"));
    }

    @Test
    void aLineStillWaitingIsDroppedWithItsPlayerAndTheNextOneStillGetsItsAnswer() {
        service.open(ann, entity);
        service.open(ben, entity);
        CompletableFuture<DialogueTurnResult> annsLine = service.say(ann, entity, "Is the well deep?");
        drain();
        CompletableFuture<DialogueTurnResult> bensLine = service.say(ben, entity, "Any fish in it?");

        service.end(ben);
        assertEquals(DialogueTurnResult.Status.CANCELLED, bensLine.join().status());
        answer(0, "Deep enough.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, annsLine.join().status());
        assertEquals(1, generations.size(), "a line whose player left is never asked of a model");

        service.open(ben, entity);
        CompletableFuture<DialogueTurnResult> again = service.say(ann, entity, "And cold?");
        drain();
        CompletableFuture<DialogueTurnResult> waiting = service.say(ben, entity, "Any fish in it?");
        service.end(ann);
        drain();

        assertEquals(DialogueTurnResult.Status.CANCELLED, again.join().status());
        assertEquals(3, generations.size(), "the line that waited behind a player who left is taken up at once");
        answer(2, "None I know of.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, waiting.join().status());
    }

    private void answer(int index, String text) {
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index), text));
        drain();
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    /** A hold provider that grants every hold and records whom the resident was asked to face. */
    private static final class Holds implements ResidentHoldPort {
        private final List<UUID> focuses = new ArrayList<>();
        private final List<Integer> ticks = new ArrayList<>();
        private int released;

        @Override
        public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
            ticks.add(maxTicks);
            if (focuses.isEmpty() || !focuses.getLast().equals(focusEntityId)) {
                focuses.add(focusEntityId);
            }
            return Result.held(UUID.nameUUIDFromBytes(actorId.toString().getBytes()), "accepted");
        }

        @Override
        public Optional<Standing> observedStanding(UUID holdId) { return Optional.of(standing(holdId)); }
        public Standing standing(UUID holdId) {
            return Standing.EFFECTIVE;
        }

        @Override
        public boolean release(UUID holdId) {
            released++;
            return true;
        }
    }

    /** Any of the three players may stand before the resident; records what was shown, for whom and to whom. */
    private final class Shown implements PlayerDialoguePort {
        private final Map<UUID, String> names = Map.of(ann, "Ann", ben, "Ben", cal, "Cal");
        private final List<String> said = new ArrayList<>();
        private boolean benNearby;
        private Presence presence = Presence.PRESENT;
        private final List<DialogueTarget> ended = new ArrayList<>();
        private final List<List<UUID>> saidTo = new ArrayList<>();
        private final List<String> sent = new ArrayList<>();
        private final List<UUID> sentFor = new ArrayList<>();
        private final List<List<UUID>> sentTo = new ArrayList<>();
        private final List<java.util.Set<UUID>> saidParticipants = new ArrayList<>(), sentParticipants = new ArrayList<>();

        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
            if (entityId.equals(secondBody)) {
                return ApiResult.success(new DialogueTarget(secondActor, secondCharacter, secondBody, playerId, names.get(playerId), "Iris"));
            }
            return ApiResult.success(new DialogueTarget(actor, character, entityId, playerId, names.get(playerId), "Bob"));
        }

        @Override
        public boolean publish(DialogueTarget expected, String text) {
            throw new AssertionError("A reply is published with its listeners.");
        }

        @Override
        public boolean publish(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
            sent.add(text);
            sentFor.add(expected.playerId());
            sentTo.add(listeners);
            sentParticipants.add(participants);
            return true;
        }

        @Override
        public boolean publish(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants,
                               java.util.function.Consumer<UUID> privateRecipient) {
            boolean accepted = publish(target, text, listeners, participants);
            listeners.stream().filter(participants::contains).forEach(privateRecipient);
            return accepted;
        }

        /** Nearby eligible listeners can include an uncommitted onlooker. */
        @Override
        public List<UUID> listeners(DialogueTarget target) {
            return List.of(ann, ben).stream().filter(other -> service.partner(other).isPresent() || benNearby && other.equals(ben)).toList();
        }

        @Override
        public void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
            said.add(text);
            saidTo.add(listeners);
            saidParticipants.add(participants);
        }

        @Override
        public void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants,
                         java.util.function.Consumer<UUID> privateRecipient) {
            said(target, text, listeners, participants);
            listeners.stream().filter(participants::contains).forEach(privateRecipient);
        }

        @Override
        public Presence presence(DialogueTarget target) {
            return presence;
        }

        @Override public void ended(DialogueTarget target, String reason) { ended.add(target); }

        @Override
        public void notice(UUID playerId, String text) {
            notices.add(text);
        }
    }
}
