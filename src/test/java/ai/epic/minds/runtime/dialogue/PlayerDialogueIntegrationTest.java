package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies queued server dispatch across the real dialogue, conversation-memory, mind and
 * durable-memory lifecycle owners: a conversation that ends is remembered by its own request, and
 * the next conversation with that character recalls it.
 * The repository and model are in-process fakes: no SQL, sockets, Paper, model runtime or clock sleeps
 * are used. A bounded queue wait observes the genuine storage worker, while the test thread alone
 * drains live-context continuations. Explicit cleanup joins that worker even on assertion failure.
 */
final class PlayerDialogueIntegrationTest {
    @Test
    void aConversationThatEndsIsRememberedAndRecalledInTheNextOne() throws Exception {
        UUID actor = UUID.randomUUID();
        UUID character = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        UUID entity = UUID.randomUUID();
        Instant time = Instant.parse("2026-10-12T12:00:00Z");
        Clock clock = Clock.fixed(time, ZoneOffset.UTC);
        Thread main = Thread.currentThread();
        BooleanSupplier serverThread = () -> Thread.currentThread() == main;
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        List<ActorMemoryEntry> rows = new CopyOnWriteArrayList<>();
        CompletableFuture<ActorMemoryEntry> committed = new CompletableFuture<>();
        CharacterMemoryRepository repository = mock(CharacterMemoryRepository.class);
        when(repository.recall(eq(character), eq(8), any())).thenAnswer(call -> List.copyOf(rows));
        when(repository.remember(any(), anyInt())).thenAnswer(call -> {
            assertFalse(serverThread.getAsBoolean());
            ActorMemoryEntry entry = call.getArgument(0);
            rows.add(entry);
            committed.complete(entry);
            return MemoryWriteResult.ACCEPTED;
        });
        ActorContextReader reader = mock(ActorContextReader.class);
        ActorSnapshot actorSnapshot = mock(ActorSnapshot.class);
        when(actorSnapshot.actorId()).thenReturn(new ActorId(actor));
        ActorContext context = mock(ActorContext.class);
        when(context.actor()).thenReturn(actorSnapshot);
        when(context.physical()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        when(context.hunger()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        when(reader.surroundings(any())).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Not captured in this test."));
        when(reader.capture(new ActorId(actor))).thenAnswer(call -> {
            assertTrue(serverThread.getAsBoolean());
            return ApiResult.success(context);
        });
        VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        List<LanguageModelRequest> requests = new ArrayList<>();
        LanguageModel model = request -> {
            assertTrue(serverThread.getAsBoolean());
            requests.add(request);
            return CompletableFuture.completedFuture(LanguageModelResult.completed(request,
                    request.intent() == LanguageModelRequest.Intent.CONVERSATION_MEMORY
                            ? new ConversationRecollection(List.of(new ConversationMemory(
                                    "Sam asked my name, and I told him it is Bob.", "people", true)), "").toJson()
                            : "My name is Bob."));
        };
        DurableActorMemory memory = new DurableActorMemory(repository, 4, 8, 8, clock);
        ActorMindService minds = new ActorMindService(reader, memory, model, serverThread, 4,
                ignored -> {
                    assertTrue(serverThread.getAsBoolean());
                    return ApiResult.success(resident);
                });
        List<String> memoryLines = new CopyOnWriteArrayList<>();
        ConversationMemoryWriter writer = new ConversationMemoryWriter(minds.detached()::generateDetached,
                minds.detached()::rememberConversation, memoryLines::add);
        DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
        List<String> published = new ArrayList<>();
        PlayerDialoguePort port = new PlayerDialoguePort() {
            @Override
            public ApiResult<DialogueTarget> capture(UUID requestedPlayer, UUID requestedEntity) {
                assertTrue(serverThread.getAsBoolean());
                return ApiResult.success(target);
            }

            @Override
            public boolean publish(DialogueTarget expected, String text) {
                assertEquals(expected, capture(player, entity).value().orElseThrow());
                published.add(text);
                return true;
            }

            @Override
            public Presence presence(DialogueTarget ignored) {
                return Presence.PRESENT;
            }

            @Override
            public void notice(UUID playerId, String text) {
            }
        };
        PlayerDialogueService dialogue = new PlayerDialogueService(minds, port, callbacks::add, serverThread,
                clock, new PlayerDialogueSettings(true, 4, 4, 6), writer,
                new ConversationHolds(java.util.Optional::empty, serverThread, callbacks::add, line -> { }), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        try {
            CompletableFuture<DialogueTurnResult> first = dialogue.say(player, entity, "Who are you?");
            runNext(callbacks); // Recall has returned from the memory worker.
            assertFalse(first.isDone());
            runNext(callbacks); // The completed reply is published.
            PublishedDialogue receipt = first.join().receipt().orElseThrow();
            assertEquals(DialogueTurnResult.Status.PUBLISHED, first.join().status());
            assertEquals(List.of(LanguageModelRequest.Intent.DIALOGUE),
                    requests.stream().map(LanguageModelRequest::intent).toList());
            assertTrue(rows.isEmpty(), "An open conversation has written nothing yet.");

            dialogue.end(player); // The memory request is made here, on the server thread.

            assertEquals(LanguageModelRequest.Intent.CONVERSATION_MEMORY, requests.get(1).intent());
            assertTrue(requests.get(1).input().contains("Who are you?"));
            assertFalse(requests.get(1).input().contains(player.toString()), "No player UUID reaches the model.");
            ActorMemoryEntry entry = committed.get(5, TimeUnit.SECONDS);
            assertEquals(character, entry.memoryIdentity());
            assertEquals(UUID.nameUUIDFromBytes((receipt.turnId() + ":memory:0").getBytes(StandardCharsets.UTF_8)),
                    entry.source().sourceId());
            assertEquals(time, entry.source().occurredAt());
            assertEquals(ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, entry.source().kind());
            assertEquals("Sam asked my name, and I told him it is Bob.", entry.summary());
            assertEquals(Optional.of(player), entry.counterpart());
            assertEquals(Optional.of("people"), entry.topic());
            assertTrue(entry.confidential());

            CompletableFuture<DialogueTurnResult> next = dialogue.say(player, entity, "Do you remember me?");
            runNext(callbacks);
            assertEquals(LanguageModelRequest.Intent.DIALOGUE, requests.get(2).intent());
            assertTrue(requests.get(2).history().isEmpty(), "A new conversation does not replay the last one.");
            assertTrue(requests.get(2).context().contains("Sam asked my name"), "The committed memory is recalled.");
            assertFalse(requests.get(2).context().contains(player.toString()), "No player UUID reaches the model.");
            assertFalse(next.isDone());
            dialogue.end(player);
            runNext(callbacks);
            assertEquals(DialogueTurnResult.Status.CANCELLED, next.join().status());
            assertEquals(List.of("My name is Bob."), published);
            assertEquals(3, requests.size(), "A conversation with no published turn asks for no memory.");
        } finally {
            dialogue.close();
            minds.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    private static void runNext(BlockingQueue<Runnable> callbacks) throws InterruptedException {
        Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertNotNull(callback, "Expected a queued server-thread continuation.");
        callback.run();
    }
}
