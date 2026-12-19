package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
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
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.dialogue.PlayerDialoguePort.Presence;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Proves when {@link PlayerDialogueService} hands a conversation to the memory writer: once,
 * whichever way the conversation ends; in stretches when it runs long; only the turns a model
 * answered; on the server thread; and never at shutdown or for a player who may no longer talk.
 *
 * <p>The mind service and the writer are mocks, the port a fake whose presence and permission the
 * test sets, and continuations a queue the test drains: no Paper, model, thread or database. What
 * the writer then does with a conversation is {@link ConversationMemoryWriterTest}'s subject.
 */
final class PlayerDialogueMemoryTest {
    private static final int IDLE_SECONDS = 300;

    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
    private final VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male",
            "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    private final FakePort port = new FakePort();
    private PlayerDialogueService service;

    @BeforeEach
    void openableConversation() {
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(call.getArgument(0), character)));
        when(minds.captureResident(any())).thenReturn(ApiResult.success(resident));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.<Binding>getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.<Binding>getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            requests.add(PlayerDialogueGrounding.ground(call.getArgument(1), resident));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        service = new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(Instant.parse("2026-11-10T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, IDLE_SECONDS), writer,
                new ConversationHolds(Optional::empty, main::get, callbacks::add, line -> { }), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    @Test
    void everyWayAConversationEndsHasItRememberedOnce() {
        List<Runnable> endings = List.of(
                () -> service.end(player),
                () -> sweepWith(Presence.OUT_OF_RANGE),
                () -> sweepWith(Presence.PLAYER_GONE),
                () -> sweepWith(Presence.RESIDENT_GONE),
                () -> {
                    for (int second = 0; second < IDLE_SECONDS; second++) {
                        service.sweep();
                    }
                },
                () -> turn("One more thing, then goodbye!", "Farewell."));
        for (Runnable ending : endings) {
            port.presence = Presence.PRESENT;
            clearInvocations(writer);
            PublishedDialogue hello = turn("Hello", "Hello, Sam.");

            ending.run();
            service.sweep();
            service.end(player);

            assertEquals(Optional.empty(), service.partner(player));
            verify(writer, times(1)).remember(eq(target), argThat(turns -> turns.getFirst().equals(hello)), any());
        }
    }

    @Test
    void aGoodbyeIsRememberedWithTheRestOfItsConversation() {
        PublishedDialogue hello = turn("Hello", "Hello, Sam.");

        PublishedDialogue goodbye = turn("Goodbye, Bob!", "Farewell.");

        verify(writer).remember(target, List.of(hello, goodbye), ConversationMemoryPrompt.Known.NOTHING);
        verify(minds).unbind(any());
    }

    @Test
    void aLongTalkIsRememberedInStretchesAndTheRestWhenItEnds() {
        List<PublishedDialogue> said = new ArrayList<>();
        for (int index = 0; index < ConversationMemoryWriter.MAX_TURNS + 2; index++) {
            said.add(turn("Question " + index, "Reply " + index));
        }

        verify(writer).remember(target, said.subList(0, ConversationMemoryWriter.MAX_TURNS), ConversationMemoryPrompt.Known.NOTHING);
        verify(minds, never()).unbind(any());
        service.end(player);

        verify(writer).remember(target, said.subList(ConversationMemoryWriter.MAX_TURNS, said.size()), ConversationMemoryPrompt.Known.NOTHING);
        verify(writer, times(2)).remember(any(), any(), any());
    }

    @Test
    void muchSpeechIsRememberedBeforeManyTurns() {
        List<PublishedDialogue> said = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            said.add(turn("p".repeat(500), "r".repeat(1_000)));
        }

        verify(writer).remember(target, said, ConversationMemoryPrompt.Known.NOTHING);
        service.end(player);
        verify(writer, times(1)).remember(any(), any(), any());
    }

    @Test
    void onlyTurnsAModelAnsweredAreRemembered() {
        PublishedDialogue first = turn("Hello", "Hello, Sam.");
        service.say(player, entity, "Are you there?");
        drain();
        generations.getLast().complete(LanguageModelResult.busyFallback(requests.getLast(),
                "I'm Bob. Give me a moment, please.", "model_busy"));
        drain();
        service.say(player, entity, "Who are you really?");
        drain();
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "As an AI model, I am Bob."));
        drain();
        PublishedDialogue last = turn("What do you grow?", "Wheat, mostly.");

        service.end(player);

        verify(writer).remember(target, List.of(first, last), ConversationMemoryPrompt.Known.NOTHING);
    }

    @Test
    void aConversationStillOpenAtShutdownIsNotRemembered() {
        turn("Hello", "Hello, Sam.");

        service.close();

        verify(minds).unbind(any());
        verifyNoInteractions(writer);
    }

    @Test
    void aPlayerWhoMayNoLongerTalkIsEndedByTheSweepAndNothingOfTheirsIsRemembered() {
        turn("Hello", "Hello, Sam.");
        port.presence = Presence.PLAYER_BARRED;
        port.permitted = false;

        service.sweep();

        assertTrue(notices.isEmpty(), notices.toString());
        assertEquals(Optional.empty(), service.partner(player));
        verify(minds).unbind(any());
        verifyNoInteractions(writer);
    }

    @Test
    void permissionIsAskedAgainWhenAConversationEndsAndAFailedReadForgetsIt() {
        turn("Hello", "Hello, Sam.");
        port.permitted = false;
        service.end(player);
        verifyNoInteractions(writer);

        port.permitted = true;
        turn("Hello again", "Hello, Sam.");
        port.permissionReadFails = true;
        service.end(player);

        verifyNoInteractions(writer);
        verify(minds, times(2)).unbind(any());
    }

    @Test
    void aConversationEndedOffTheServerThreadIsRememberedOnIt() {
        PublishedDialogue hello = turn("Hello", "Hello, Sam.");
        main.set(false);

        service.end(player);

        verifyNoInteractions(writer);
        main.set(true);
        drain();
        verify(writer).remember(target, List.of(hello), ConversationMemoryPrompt.Known.NOTHING);
    }

    /** Says one line, has the model answer it, and returns the published turn. */
    private PublishedDialogue turn(String input, String reply) {
        CompletableFuture<DialogueTurnResult> result = service.say(player, entity, input);
        drain();
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), reply));
        drain();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, result.join().status());
        return result.join().receipt().orElseThrow();
    }

    private void sweepWith(Presence presence) {
        port.presence = presence;
        service.sweep();
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    /** Fixed participants; the test sets what the sweep and the permission question are answered. */
    private final class FakePort implements PlayerDialoguePort {
        private Presence presence = Presence.PRESENT;
        private boolean permitted = true;
        private boolean permissionReadFails;

        @Override
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
            assertTrue(main.get());
            return ApiResult.success(target);
        }

        @Override
        public boolean publish(DialogueTarget expected, String text) {
            return true;
        }

        @Override
        public Presence presence(DialogueTarget ignored) {
            return presence;
        }

        @Override
        public boolean permitted(UUID playerId) {
            assertTrue(main.get(), "permission is read on the server thread");
            assertEquals(player, playerId);
            if (permissionReadFails) {
                throw new IllegalStateException("permission provider failed");
            }
            return permitted;
        }

        @Override
        public void notice(UUID playerId, String text) {
            notices.add(text);
        }
    }
}
