package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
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

/** Shared offline dialogue fixture with a deterministic resident, main-thread dispatcher and fake provider. */
abstract class PlayerDialogueTestFixture {
    final ActorMindService minds = mock(ActorMindService.class);
    final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    final AtomicBoolean mainThread = new AtomicBoolean(true);
    final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    final List<LanguageModelRequest> requests = new ArrayList<>();
    final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    final Map<UUID, VillagerMindContext> residents = new HashMap<>();
    final FakePort port = new FakePort();
    final UUID player = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID character = UUID.randomUUID();
    final UUID entity = UUID.randomUUID();
    final Instant now = Instant.parse("2026-10-12T12:00:00Z");
    final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    PlayerDialogueService service;

    @BeforeEach
    void existingResident() {
        port.targets.put(entity, target(actor, character, entity, player));
        residents.put(actor, resident(actor, character, "Bob"));
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(
                call.getArgument(0), residents.get(call.getArgument(0)).characterId())));
        when(minds.captureResident(any())).thenAnswer(call -> {
            assertTrue(mainThread.get());
            Binding binding = call.getArgument(0);
            return ApiResult.success(residents.get(binding.actorId()));
        });
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenAnswer(call -> {
            assertTrue(mainThread.get());
            return CompletableFuture.completedFuture(List.of());
        });
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            assertTrue(mainThread.get());
            PlayerDialoguePrompt prompt = call.getArgument(1);
            requests.add(PlayerDialogueGrounding.ground(prompt, residents.get(prompt.binding().actorId())));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        service = service(8, 4);
    }

    ResidentHoldPort enableProactiveHold() {
        ResidentHoldPort owner = mock(ResidentHoldPort.class);
        UUID id = UUID.randomUUID();
        when(owner.hold(any(), any(), anyInt())).thenReturn(ResidentHoldPort.Result.held(id, "held"));
        when(owner.standing(id)).thenReturn(ResidentHoldPort.Standing.EFFECTIVE);
        when(owner.observedStanding(id)).thenReturn(Optional.of(ResidentHoldPort.Standing.EFFECTIVE));
        when(owner.leaving(id)).thenReturn(Optional.empty());
        when(owner.release(id)).thenReturn(true);
        var holds = new ConversationHolds(() -> Optional.of(owner), mainThread::get, callbacks::add,
                line -> { });
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6), writer, holds, ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        return owner;
    }

    PlayerDialogueService service(int sessions, int pending) {
        return new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, sessions, pending, 6), writer, unheld(), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    ConversationHolds unheld() {
        return new ConversationHolds(Optional::empty, mainThread::get, callbacks::add, line -> { });
    }

    void complete(int index, String text) {
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index), text));
        drain();
    }

    void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    UUID addResident(UUID owner) {
        UUID nextActor = UUID.randomUUID();
        UUID nextCharacter = UUID.randomUUID();
        UUID nextEntity = UUID.randomUUID();
        port.targets.put(nextEntity, target(nextActor, nextCharacter, nextEntity, owner));
        residents.put(nextActor, resident(nextActor, nextCharacter, "Bob"));
        return nextEntity;
    }

    static DialogueTarget target(UUID actor, UUID character, UUID entity, UUID player) {
        return new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
    }

    static VillagerMindContext resident(UUID actor, UUID character, String name) {
        return new VillagerMindContext(actor, character, name, "farmer", "male", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    }

    /** Recaptures immutable fake participants on every send, preserving the real port's freshness gate. */
    final class FakePort implements PlayerDialoguePort {
        java.util.OptionalInt tick = java.util.OptionalInt.empty();

        @Override
        public java.util.OptionalInt currentServerTick() { return tick; }

        final Map<UUID, DialogueTarget> targets = new HashMap<>();
        final List<String> sent = new ArrayList<>();
        final List<String> privateReplies = new ArrayList<>();

        @Override
        public boolean privateResidentReply(DialogueTarget target, String text) {
            privateReplies.add(text);
            return true;
        }

        @Override
        public boolean publish(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
            if (!publish(target, text)) { return false; }
            if (participants.contains(target.playerId())) { privateReplies.add(text); }
            return true;
        }

        final List<DialogueTarget> starts = new ArrayList<>();
        @Override public void opened(DialogueTarget target) { starts.add(target); }
        final List<String> notices = new ArrayList<>();
        boolean crouching;
        @Override public boolean seesPlayerCrouching(DialogueTarget target) { return crouching; }
        boolean available = true;
        boolean residentCanSeePlayer = true;
        int captures;

        @Override
        public ApiResult<DialogueTarget> capture(UUID player, UUID body) {
            if (!residentCanSeePlayer) { return ApiResult.failure(ApiOutcome.NOT_FOUND, "unseen", "Out of sight."); }
            return captureOpen(player, body);
        }

        @Override
        public ApiResult<DialogueTarget> captureOpen(UUID player, UUID body) {
            assertTrue(mainThread.get());
            captures++;
            DialogueTarget target = targets.get(body);
            return available && target != null
                    ? ApiResult.success(new DialogueTarget(target.actorId(), target.characterId(), body, player,
                            target.playerName(), target.residentName()))
                    : ApiResult.failure(ApiOutcome.NOT_FOUND, "unavailable", "Not available.");
        }

        @Override
        public boolean publish(DialogueTarget target, String text) {
            ApiResult<DialogueTarget> current = capture(target.playerId(), target.entityId());
            if (!current.succeeded() || !target.equals(current.value().orElseThrow())) {
                return false;
            }
            sent.add(text);
            return true;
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
