package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.runtime.budget.SpendTotal;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Checks what {@link ActorMindService} does with a request its provider has already been given.
 *
 * <p>Such a request is paid for whatever becomes of it, so the service never cuts one short for a
 * caller or binding that has gone: the caller's future is cancelled, the provider future runs out,
 * the spend settles at the provider's own usage, and the dropped request stops speaking for its
 * actor at once while keeping its place in the total until the provider is done. A memory summary
 * never takes the actor's one dialogue place. Replacement and close are covered by
 * {@code ActorMindServiceTest}, and a request made outside any conversation by {@code DetachedMindTest}. Fake providers hand back futures the test completes itself; the
 * repository is a mock and no Paper, model or transport is started.
 */
final class ActorMindSentRequestTest {
    private final ActorContextReader contexts = mock(ActorContextReader.class);
    private final DurableActorMemory memory =
            new DurableActorMemory(mock(CharacterMemoryRepository.class), 8, 8, 16, Clock.systemUTC());
    private final UUID actorId = UUID.randomUUID();
    private final UUID identity = UUID.randomUUID();

    @BeforeEach
    void existingActor() {
        when(contexts.surroundings(any())).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Not captured in this test."));
        when(contexts.capture(any(ActorId.class))).thenAnswer(call -> {
            ActorSnapshot actor = mock(ActorSnapshot.class);
            when(actor.actorId()).thenReturn(call.getArgument(0));
            ActorContext context = mock(ActorContext.class);
            when(context.actor()).thenReturn(actor);
            return ApiResult.success(context);
        });
    }

    @AfterEach
    void closeMemoryWorker() throws Exception {
        memory.closeAsync().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aSummaryStillOutDoesNotRefuseTheActorsNextLineButASecondDialogueIsRefused() {
        List<LanguageModelRequest> sent = new ArrayList<>();
        ActorMindService service = service(request -> {
            sent.add(request);
            return new CompletableFuture<>();
        }, 4, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest summary = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.MEMORY_SUMMARY, "", "", "Summarize.", 96);

        assertFalse(service.generate(binding, summary).isDone());
        assertFalse(service.generate(binding, request()).isDone(),
                "a line spoken while the last line's summary is out is still answered");
        LanguageModelResult second = service.generate(binding, request()).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, second.status());
        assertEquals("This actor already has pending generation.", second.reason());
        assertEquals(List.of(LanguageModelRequest.Intent.MEMORY_SUMMARY, LanguageModelRequest.Intent.DIALOGUE),
                sent.stream().map(LanguageModelRequest::intent).toList());
    }

    @Test
    void aCachePrewarmStillOutNeverRefusesThePlayersLineButIsRefusedBesideOne() {
        List<LanguageModelRequest> sent = new ArrayList<>();
        ActorMindService service = service(request -> {
            sent.add(request);
            return new CompletableFuture<>();
        }, 4, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();

        assertFalse(service.generate(binding, request().asPrewarm()).isDone());
        assertFalse(service.generate(binding, request()).isDone(), "the player's first line runs beside the pre-warm");
        LanguageModelResult late = service.generate(binding, request().asPrewarm()).join();

        assertEquals("This actor already has pending generation.", late.reason(), "nothing to warm while a turn is out");
        assertEquals(List.of(true, false), sent.stream().map(LanguageModelRequest::prewarm).toList());
    }

    @Test
    void callerCancellationDropsTheResultLeavesTheSentRequestRunningAndFreesTheActor() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        ActorMindService service = service(request -> calls.incrementAndGet() == 1
                ? backend : CompletableFuture.completedFuture(LanguageModelResult.completed(request, "Ready.")),
                2, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest first = request();
        CompletableFuture<LanguageModelResult> pending = service.generate(binding, first);

        assertTrue(pending.cancel(true));
        assertFalse(backend.isDone(), "a request the provider already has is paid for, so it is left to finish");
        assertEquals(LanguageModelResult.Status.COMPLETED, service.generate(binding, request()).join().status());

        backend.complete(LanguageModelResult.completed(first, "Late."));
        assertTrue(pending.isCancelled());
    }

    @Test
    void aDroppedRequestKeepsItsPlaceInTheTotalUntilTheProviderIsDone() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        ActorMindService service = service(request -> calls.incrementAndGet() == 1
                ? backend : CompletableFuture.completedFuture(LanguageModelResult.completed(request, "Ready.")),
                1, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest first = request();
        service.generate(binding, first).cancel(true);

        assertEquals("Generation capacity is exhausted.", service.generate(binding, request()).join().reason());
        backend.complete(LanguageModelResult.completed(first, "Late."));
        assertEquals(LanguageModelResult.Status.COMPLETED, service.generate(binding, request()).join().status());
    }

    @Test
    void unbindingDropsARequestWithoutCuttingItShortAndItSettlesAtItsRealCost() {
        List<List<SpendTotal>> saved = new CopyOnWriteArrayList<>();
        InferenceBudget metered = new InferenceBudget(SpendLimits.from(new MemoryConfiguration()), List.of(),
                ModelPricing.known("claude-haiku-5-5").orElseThrow(), intent -> 1_000, new com.google.gson.Gson()::toJson, Clock.systemUTC(), increments -> {
                    saved.add(increments);
                    return CompletableFuture.completedFuture(null);
                }, java.util.logging.Logger.getAnonymousLogger());
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        LanguageModel model = mock(LanguageModel.class);
        when(model.generate(any())).thenReturn(backend);
        ActorMindService service = service(model, 2, metered);
        Binding binding = service.bind(actorId).value().orElseThrow();
        CompletableFuture<LanguageModelResult> pending =
                service.generate(binding, request(), Optional.of(UUID.randomUUID()));
        ArgumentCaptor<LanguageModelRequest> grounded = ArgumentCaptor.forClass(LanguageModelRequest.class);
        verify(model).generate(grounded.capture());

        assertTrue(service.unbind(binding));

        assertTrue(pending.isCancelled(), "the caller gets no result");
        assertFalse(backend.isDone(), "the provider request runs out");
        assertTrue(saved.isEmpty(), "nothing is charged until the provider answers");
        backend.complete(LanguageModelResult.completed(grounded.getValue(), "Nobody hears this.")
                .withUsage(ModelUsage.measured(1_000, 20, 0, 0)));
        assertEquals(1_000 * 100L + 20 * 500L, saved.getFirst().getFirst().nanoUsd(),
                "charged what it cost, not the reserved worst case");
    }

    private ActorMindService service(LanguageModel model, int capacity, InferenceBudget budget) {
        return new ActorMindService(contexts, memory, model, () -> true, capacity,
                actor -> ApiResult.success(new VillagerMindContext(actor, identity, "Mara", "stone_mason", "female",
                        "village-west", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed")), budget);
    }

    private LanguageModelRequest request() {
        return new LanguageModelRequest(actorId, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "", "Hello", 96);
    }
}
