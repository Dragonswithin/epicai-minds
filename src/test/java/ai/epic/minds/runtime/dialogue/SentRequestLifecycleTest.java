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
import ai.epic.minds.llm.LanguageModelRequest.Intent;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.runtime.budget.SpendTotal;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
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
import java.util.logging.Logger;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Proves, across the real dialogue service, memory writer, mind service and spend budget, that a
 * model request already sent is never cut short by the conversation around it.
 *
 * <p>Both faults this guards were found on the test server: a line spoken while an earlier request for the
 * same resident was still out must be answered, and a talk that ends (or a reply nobody will hear)
 * must leave its request to finish and be charged what it cost rather than its reserved worst
 * case. A conversation's memory is asked for when it ends, by a request that belongs to no
 * conversation, so it is the request most often still out when the next line comes. The
 * provider is a fake whose futures the test completes by hand, so "still out" is exact; the
 * repository is a mock, and the budget prices requests as Claude Haiku 5.5 and records every
 * saved charge. No Paper, socket, SQL or model is used. The test thread is the server thread and
 * alone drains the queued continuations; cleanup joins the storage worker.
 */
final class SentRequestLifecycleTest {
    private static final long REPLY_COST = 1_000 * 100L + 20 * 500L;
    private static final String REPLY = "My name is Bob.";

    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final Thread main = Thread.currentThread();
    private final BooleanSupplier serverThread = () -> Thread.currentThread() == main;
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final List<LanguageModelRequest> sent = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> answers = new ArrayList<>();
    private final List<List<SpendTotal>> charged = new CopyOnWriteArrayList<>();
    private final List<ActorMemoryEntry> rows = new CopyOnWriteArrayList<>();
    private final List<String> published = new ArrayList<>();
    private final List<String> memoryLines = new CopyOnWriteArrayList<>();
    private final CharacterMemoryRepository repository = mock(CharacterMemoryRepository.class);
    private final ActorMindService minds;
    private final PlayerDialogueService dialogue;

    SentRequestLifecycleTest() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-09T12:00:00Z"), ZoneOffset.UTC);
        when(repository.recall(eq(character), eq(8), any())).thenAnswer(call -> List.copyOf(rows));
        when(repository.remember(any(), anyInt())).thenAnswer(call -> {
            rows.add(call.getArgument(0));
            return MemoryWriteResult.ACCEPTED;
        });
        ActorSnapshot snapshot = mock(ActorSnapshot.class);
        when(snapshot.actorId()).thenReturn(new ActorId(actor));
        ActorContext context = mock(ActorContext.class);
        when(context.actor()).thenReturn(snapshot);
        when(context.physical()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        when(context.hunger()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        ActorContextReader reader = mock(ActorContextReader.class);
        when(reader.surroundings(any())).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Not captured in this test."));
        when(reader.capture(new ActorId(actor))).thenReturn(ApiResult.success(context));
        VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        LanguageModel model = request -> {
            sent.add(request);
            CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
            answers.add(answer);
            return answer;
        };
        InferenceBudget budget = new InferenceBudget(SpendLimits.from(new MemoryConfiguration()), List.of(),
                ModelPricing.known("claude-haiku-5-5").orElseThrow(), intent -> 1_000, new com.google.gson.Gson()::toJson, clock, increments -> {
                    charged.add(increments);
                    return CompletableFuture.completedFuture(null);
                }, Logger.getAnonymousLogger());
        minds = new ActorMindService(reader, new DurableActorMemory(repository, 4, 8, 8, clock), model,
                serverThread, 8, ignored -> ApiResult.success(resident), budget);
        ConversationMemoryWriter writer = new ConversationMemoryWriter(minds.detached()::generateDetached,
                minds.detached()::rememberConversation, memoryLines::add);
        DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
        PlayerDialoguePort port = new PlayerDialoguePort() {
            @Override
            public ApiResult<DialogueTarget> capture(UUID requestedPlayer, UUID requestedEntity) {
                return ApiResult.success(target);
            }

            @Override
            public boolean publish(DialogueTarget expected, String text) {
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
        dialogue = new PlayerDialogueService(minds, port, callbacks::add, serverThread, clock,
                new PlayerDialogueSettings(true, 4, 4, 6), writer,
                new ConversationHolds(Optional::empty, serverThread, callbacks::add, line -> { }), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
    }

    @AfterEach
    void closeOwners() throws Exception {
        dialogue.close();
        minds.closeAsync().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aTalkThatEndsIsRememberedByARequestOfItsOwnThatFinishesAtItsRealCost() throws Exception {
        CompletableFuture<DialogueTurnResult> turn = say("Who are you?");
        answer(0);
        runNext(); // The reply is published.
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(List.of(Intent.DIALOGUE), intents(), "nothing more is asked for a line while its talk is open");

        dialogue.end(player);

        assertEquals(List.of(Intent.DIALOGUE, Intent.CONVERSATION_MEMORY), intents());
        assertFalse(answers.get(1).isDone(), "the memory request outlives the conversation it is about");
        assertEquals(1, charged.size());
        remember(1, "Sam asked me who I am.");
        awaitRows(1);
        assertEquals(2, charged.size());
        assertEquals(REPLY_COST, charged.get(1).getFirst().nanoUsd(), "charged what it cost, not its reserved worst case");
        ActorMemoryEntry row = rows.getFirst();
        assertEquals(character, row.memoryIdentity());
        assertEquals(Optional.of(player), row.counterpart());
        assertEquals(Optional.of("personal"), row.topic());
        assertEquals("Sam asked me who I am.", row.summary());
        awaitMemoryLine("Conversation memory: outcome=kept count=1 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=stored character=" + character + " actor=" + actor
                + " player=" + player);
    }

    @Test
    void theNextTalkIsAnsweredWhileTheLastOnesMemoryIsStillOut() throws Exception {
        say("Who are you?");
        answer(0);
        runNext();
        dialogue.end(player);
        assertEquals(List.of(Intent.DIALOGUE, Intent.CONVERSATION_MEMORY), intents());

        CompletableFuture<DialogueTurnResult> second = say("And what do you do?");

        assertEquals(List.of(Intent.DIALOGUE, Intent.CONVERSATION_MEMORY, Intent.DIALOGUE), intents(),
                "the resident answers the next talk although the last one's memory has not returned");
        assertFalse(answers.get(1).isDone(), "and the memory request is left to finish");
        answer(2);
        runNext();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, second.join().status());
        assertEquals(List.of(REPLY, REPLY), published);

        remember(1, "Sam asked me who I am.");
        awaitRows(1);
        assertEquals(3, charged.size());
        assertTrue(charged.stream().allMatch(saved -> saved.getFirst().nanoUsd() == REPLY_COST),
                "every request was charged what the provider reported");
    }

    @Test
    void aReplyStillOutWhenTheTalkEndsIsLeftToFinishAndNeverPublished() throws Exception {
        CompletableFuture<DialogueTurnResult> turn = say("Who are you?");

        dialogue.end(player);

        assertEquals(DialogueTurnResult.Status.CANCELLED, turn.join().status());
        assertFalse(answers.get(0).isDone(), "the reply request already sent is not cut short");
        assertTrue(charged.isEmpty());
        answer(0);
        assertEquals(REPLY_COST, charged.getFirst().getFirst().nanoUsd());
        assertTrue(published.isEmpty());

        CompletableFuture<DialogueTurnResult> again = say("Hello again");
        assertEquals(List.of(Intent.DIALOGUE, Intent.DIALOGUE), intents(),
                "the dropped request no longer speaks for the resident");
        answer(1);
        runNext();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, again.join().status());
    }

    /** Sends one line and runs the recall continuation, after which the reply has been asked for. */
    private CompletableFuture<DialogueTurnResult> say(String line) throws InterruptedException {
        CompletableFuture<DialogueTurnResult> turn = dialogue.say(player, entity, line);
        runNext();
        return turn;
    }

    /** Has the provider answer its request at this index with the fixed reply and a measured usage. */
    private void answer(int index) {
        answers.get(index).complete(LanguageModelResult.completed(sent.get(index), REPLY)
                .withUsage(ModelUsage.measured(1_000, 20, 0, 0)));
    }

    /** Has the provider answer the memory request at this index with one memory and a measured usage. */
    private void remember(int index, String memory) {
        answers.get(index).complete(LanguageModelResult.completed(sent.get(index),
                        new ConversationRecollection(List.of(new ConversationMemory(memory, ConversationMemory.PERSONAL,
                                false)), "").toJson())
                .withUsage(ModelUsage.measured(1_000, 20, 0, 0)));
    }

    private List<Intent> intents() {
        return sent.stream().map(LanguageModelRequest::intent).toList();
    }

    private void runNext() throws InterruptedException {
        Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertNotNull(callback, "Expected a queued server-thread continuation.");
        callback.run();
    }

    private void awaitMemoryLine(String line) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!memoryLines.contains(line) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(List.of(line), List.copyOf(memoryLines));
    }

    private void awaitRows(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (rows.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(count, rows.size());
    }
}
