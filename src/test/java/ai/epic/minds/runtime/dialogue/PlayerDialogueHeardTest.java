package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Proves the two things Sam asked of a conversation on 2026-11-10: it can be opened by an act
 * that asks no model, and it is heard.
 *
 * <p>The first group opens conversations through {@link PlayerDialogueService#open}, as a
 * right-click does: the player is told, no model or memory is touched, a silent one ends after
 * half a minute, and a first line still waits for a resident that has not stopped yet. The second
 * group follows a line and its reply to their listeners: the line is shown when it is taken, the
 * reply is composed for the listeners of that moment and shown to them and nobody who came later,
 * and what the player once said in confidence stays out of a prompt that others will hear. Mocked
 * mind and memory owners and manually drained callbacks keep this free of Paper, threads and a
 * database.
 */
final class PlayerDialogueHeardTest {
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private final HeardPort port = new HeardPort();
    private final Holds villagers = new Holds();
    private final UUID player = UUID.randomUUID();
    private final UUID neighbour = UUID.randomUUID();
    private final UUID latecomer = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = discreetCharacter();
    private final UUID entity = UUID.randomUUID();
    private final Map<UUID, VillagerMindContext> residents = new HashMap<>();
    private List<ActorMemoryEntry> recalled = List.of();
    private PlayerDialogueService service;

    @BeforeEach
    void aResidentWhoCanBeTalkedTo() {
        port.targets.put(entity, new DialogueTarget(actor, character, entity, player, "Sam", "Bob"));
        residents.put(actor, resident(actor, character, "Bob"));
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(
                call.getArgument(0), residents.get(call.<UUID>getArgument(0)).characterId())));
        when(minds.captureResident(any())).thenAnswer(call ->
                ApiResult.success(residents.get(call.<Binding>getArgument(0).actorId())));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.getArgument(0)));
        when(minds.spendRefusal(any(), any())).thenReturn(Optional.empty());
        when(minds.recall(any(), anyInt(), any())).thenAnswer(call -> CompletableFuture.completedFuture(recalled));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, residents.get(prompt.binding().actorId())));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        configureIdleSeconds(300);
    }

    private void configureIdleSeconds(int seconds) {
        ConversationHolds holds = new ConversationHolds(() -> Optional.of(villagers), () -> true, callbacks::add, line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, () -> true, Clock.fixed(NOON, ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, seconds), writer, holds, ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    @Test
    void aRateRefusalKeepsTheConversationOpenAndADaysCapEndsIt() {
        service.open(player, entity);
        when(minds.spendRefusal(any(), any())).thenReturn(Optional.of("spend_player_rate"));
        assertEquals("spend_player_rate", service.say(player, entity, "One more thing.").join().reason());
        assertEquals(Optional.of(entity), service.partner(player), "told to wait a moment, the talk goes on");

        when(minds.spendRefusal(any(), any())).thenReturn(Optional.of("spend_player_day"));
        assertEquals("spend_player_day", service.say(player, entity, "And another.").join().reason());
        assertEquals(Optional.empty(), service.partner(player), "a day's cap ends it");
    }

    @Test
    void losingOptionalPositionEvidenceCannotStrandTheNewHoldOrReleaseItTwice() {
        port.positionUnavailable = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        seconds(3);
        assertTrue(service.chatFocus(player).isPresent());
        service.end(player);
        assertEquals(1, villagers.released);
        assertFalse(service.talking(actor));
        assertTrue(notices.isEmpty());
    }

    @Test
    void aClickSilentlyOpensAConversationWithoutAskingAModel() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));

        assertEquals(Optional.of(entity), service.partner(player));
        assertTrue(service.talking(actor));
        assertEquals(1, villagers.requests, "the resident is held for the conversation");
        assertTrue(notices.isEmpty(), notices.toString());
        verify(minds, never()).recall(any(), anyInt(), any());
        verify(minds, never()).generateDialogue(any(), any());
        assertTrue(port.said.isEmpty());

        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity), "a second click finds it open");
        assertTrue(notices.isEmpty(), notices.toString());
        assertEquals(1, villagers.requests);
    }

    @Test
    void aConversationOpenedByAClickAndLeftSilentEndsAfterOneMinuteButNotOnceSomethingWasSaid() {
        List<DialogueTarget> rested = new ArrayList<>();
        service.onSilentOpeningEnd(rested::add);
        service.open(player, entity);
        seconds(59);
        assertTrue(rested.isEmpty());
        assertEquals(Optional.of(entity), service.partner(player));
        assertTrue(villagers.requests >= 6, "the owner renews the same resident's lease every ten seconds");
        seconds(1);
        assertEquals(Optional.empty(), service.partner(player));
        assertTrue(notices.isEmpty(), notices.toString());
        assertEquals(1, villagers.released);
        assertEquals(List.of(actor), rested.stream().map(DialogueTarget::actorId).toList());
        assertEquals(List.of(player), rested.stream().map(DialogueTarget::playerId).toList());

        service.open(player, entity);
        turn("Good morning.");
        seconds(120);
        assertEquals(Optional.of(entity), service.partner(player), "a talk that was spoken in keeps the usual silence");
    }

    @Test
    void aShortPostAnswerTimeoutCannotCutTheMinuteOfOpeningSilenceShort() {
        configureIdleSeconds(30);
        service.open(player, entity);
        seconds(59);
        assertTrue(service.chatFocus(player).isPresent());
        turn("Good morning.");
        seconds(29);
        assertTrue(service.chatFocus(player).isPresent());
        seconds(1);
        assertTrue(service.chatFocus(player).isEmpty());
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void aClickOnAResidentFinishingATaskIsSilentAndTheFirstLineWaitsForIt() {
        villagers.standing = ResidentHoldPort.Standing.pending("finishing_field_work");

        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertTrue(notices.isEmpty(), notices.toString());

        CompletableFuture<DialogueTurnResult> first = service.say(player, entity, "Hello.");
        drain();
        verify(minds, never()).recall(any(), anyInt(), any());
        assertEquals(List.of("Hello."), port.said, "the line is heard at once");

        villagers.standing = ResidentHoldPort.Standing.EFFECTIVE;
        seconds(1);
        drain();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Morning."));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());
    }

    @Test
    void aRefusedClickPreservesTheOldConversationAndAnEligibleClickSwitchesSilently() {
        UUID secondPlayer = UUID.randomUUID();
        UUID secondEntity = UUID.randomUUID();
        UUID secondActor = UUID.randomUUID();
        port.targets.put(secondEntity, new DialogueTarget(secondActor, UUID.randomUUID(), secondEntity, player, "Sam", "Ada"));
        residents.put(secondActor, resident(secondActor, port.targets.get(secondEntity).characterId(), "Ada"));

        service.open(player, entity);
        port.asOther = secondPlayer;
        assertEquals(PlayerDialogueService.OPENED, service.open(secondPlayer, entity), "a second player joins");
        assertTrue(notices.isEmpty(), notices.toString());
        service.end(secondPlayer);
        port.asOther = null;

        port.residentSeesPlayer = false;
        assertEquals("dialogue_target_unavailable", service.open(player, secondEntity));
        assertEquals(Optional.of(entity), service.partner(player), "a refused click ends nothing");

        port.residentSeesPlayer = true;
        assertEquals(PlayerDialogueService.OPENED, service.open(player, secondEntity));
        assertEquals(Optional.of(secondEntity), service.partner(player));
        assertFalse(service.talking(actor));
        assertTrue(notices.isEmpty(), notices.toString());
    }

    @Test
    void aLineIsShownToThoseListeningWhenItIsTakenAndARefusedOneToNobody() {
        port.listening = List.of(neighbour, player);

        service.say(player, entity, "Where is the well?");
        assertEquals(List.of("Where is the well?"), port.said);
        assertEquals(List.of(List.of(neighbour)), port.saidTo, "the speaker is never their own listener");

        service.say(player, entity, "Hello?");
        assertEquals(1, port.said.size(), "a line refused while a reply is awaited is shown to nobody");
    }

    @Test
    void aReplyIsComposedForTheListenersOfThatMomentAndShownToThemAlone() {
        port.listening = List.of(neighbour);
        CompletableFuture<DialogueTurnResult> asked = service.say(player, entity, "Where is the well?");
        drain();
        assertTrue(requests.getFirst().context().contains("\"others_nearby_can_hear_what_you_say\":true"));

        port.listening = List.of(neighbour, latecomer);
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Past the smithy."));
        drain();

        assertEquals(DialogueTurnResult.Status.PUBLISHED, asked.join().status());
        assertEquals(List.of("Past the smithy."), port.sent);
        assertEquals(List.of(List.of(neighbour)), port.sentTo, "somebody who came later did not hear it composed");
    }

    @Test
    void whatThePlayerSaidInConfidenceStaysOutOfAPromptOthersWillHear() {
        recalled = List.of(told("Sam hid his emeralds under the old oak.", true), told("Sam keeps a grey horse.", false));

        turn("What do you remember of me?");
        assertTrue(requests.getFirst().context().contains("old oak"), "alone, the resident remembers it");
        assertFalse(requests.getFirst().context().contains("others_nearby_can_hear_what_you_say"));

        port.listening = List.of(neighbour);
        turn("And what did I tell you about my emeralds?");
        String overheard = requests.getLast().context();
        assertFalse(overheard.contains("old oak"));
        assertTrue(overheard.contains("grey horse"));
        assertTrue(overheard.contains(
                "\"they_told_you_things_in_confidence_which_you_will_not_speak_of_while_others_listen\":true"));
    }

    @Test
    void aFailedReadOfWhoListensMeansNobodyHearsTheReplyButThePlayer() {
        port.listenersFail = true;
        recalled = List.of(told("Sam hid his emeralds under the old oak.", true));

        turn("What did I tell you?");

        assertTrue(requests.getFirst().context().contains("old oak"));
        assertEquals(List.of(List.of()), port.sentTo, "a reply that may hold a confidence goes to its player alone");
    }

    @Test
    void theExactEvaluatedNoActionFutureMovementPromiseIsNeverPublishedOrRemembered() {
        refuseUnsupportedMovement("Oh, I'm not sure why I'm down here like this, friend, and I'd rather not say I know when I don't. "
                + "I'll come over in my own time, I'm in no hurry. Who might you be?");
    }

    @Test
    void theReportedComeOutPromiseIsRefusedWithoutAPathOrExecutionCertificate() {
        refuseUnsupportedMovement("I'll come out to you.");
    }

    private void refuseUnsupportedMovement(String words) {
        var turn = service.say(player, entity, "Can you come over to me?");
        drain();
        var request = requests.getFirst();
        var usage = ai.epic.minds.llm.ModelUsage.measured(4388, 71, 0, 0);
        var result = new LanguageModelResult(request.actorId(), request.requestId(), request.intent(),
                LanguageModelResult.Status.COMPLETED, words, "", usage, Optional.empty());
        generations.getFirst().complete(result);
        drain();
        assertEquals("dialogue_movement_unconfirmed", turn.join().reason());
        assertEquals(DialogueTurnResult.Status.UNAVAILABLE, turn.join().status());
        assertTrue(port.sent.isEmpty());
        assertTrue(turn.join().receipt().isEmpty());
        assertEquals(usage, result.usage(), "Publication refusal never erases the already charged provider result");
        assertEquals(1, generations.size(), "No replacement provider call");
        service.end(player);
        drain();
        verify(writer, never()).remember(any(), any(), any());
    }

    private CompletableFuture<DialogueTurnResult> turn(String input) {
        int index = generations.size();
        CompletableFuture<DialogueTurnResult> result = service.say(player, entity, input);
        drain();
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index), "Reply."));
        drain();
        return result;
    }

    private void seconds(int seconds) {
        for (int index = 0; index < seconds; index++) {
            service.sweep();
        }
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    private ActorMemoryEntry told(String text, boolean confidential) {
        return new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(player),
                Optional.of("personal"), confidential, java.util.Optional.empty());
    }

    private static VillagerMindContext resident(UUID actor, UUID character, String name) {
        return new VillagerMindContext(actor, character, name, "farmer", "male", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    }

    /** A character drawn as one that keeps a confidence, so the rule under test is the one that decides. */
    private static UUID discreetCharacter() {
        for (long index = 0; index < 10_000; index++) {
            UUID candidate = new UUID(77, index);
            Level discretion = PersonaTraits.of(candidate).level(Trait.DISCRETION);
            if (discretion != Level.VERY_LOW && discretion != Level.LOW) {
                return candidate;
            }
        }
        throw new IllegalStateException("No discreet character among ten thousand.");
    }

    /** A hold provider that grants every hold and reports the standing the test sets. */
    private static final class Holds implements ResidentHoldPort {
        private Standing standing = Standing.EFFECTIVE;
        private int requests;
        private int released;

        @Override
        public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
            requests++;
            return Result.held(UUID.nameUUIDFromBytes(actorId.toString().getBytes()), "accepted");
        }

        @Override
        public Standing standing(UUID holdId) {
            return standing;
        }

        @Override
        public boolean release(UUID holdId) {
            released++;
            return true;
        }
    }

    /** Fixed participants and the listeners the test sets; records what was shown and to whom. */
    private final class HeardPort implements PlayerDialoguePort {
        boolean positionUnavailable;

        @Override
        public Optional<ai.epic.core.api.WorldPosition> playerPosition(UUID playerId) {
            if (positionUnavailable) { throw new IllegalStateException("position unavailable"); }
            return Optional.empty();
        }
        private final Map<UUID, DialogueTarget> targets = new HashMap<>();
        private final List<String> said = new ArrayList<>();
        private final List<List<UUID>> saidTo = new ArrayList<>();
        private final List<String> sent = new ArrayList<>();
        private final List<List<UUID>> sentTo = new ArrayList<>();
        private List<UUID> listening = List.of();
        private boolean listenersFail;
        private boolean residentSeesPlayer = true;
        /** When set, captures answer for this player instead of the target's own. */
        private UUID asOther;

        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
            if (!residentSeesPlayer) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "player_dialogue_target_unreachable", "Unseen.");
            }
            DialogueTarget known = targets.get(entityId);
            return ApiResult.success(asOther == null ? known : new DialogueTarget(known.actorId(), known.characterId(),
                    entityId, asOther, "Ana", known.residentName()));
        }

        @Override
        public ApiResult<DialogueTarget> captureOpen(UUID playerId, UUID entityId) {
            return ApiResult.success(targets.get(entityId));
        }

        @Override
        public boolean publish(DialogueTarget expected, String text) {
            throw new AssertionError("A reply is published with its listeners.");
        }

        @Override
        public boolean publish(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
            sent.add(text);
            sentTo.add(listeners);
            return true;
        }

        @Override
        public List<UUID> listeners(DialogueTarget target) {
            if (listenersFail) {
                throw new IllegalStateException("no body to measure from");
            }
            return listening;
        }

        @Override
        public void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
            said.add(text);
            saidTo.add(listeners);
        }

        @Override
        public Presence presence(DialogueTarget target) {
            return Presence.PRESENT;
        }

        @Override
        public void notice(UUID playerId, String text) {
            notices.add(text);
        }
    }
}
