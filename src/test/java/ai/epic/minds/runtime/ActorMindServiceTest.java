package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.DisabledLanguageModel;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.runtime.budget.SpendTotal;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Exercises actor-memory and generation lifecycle using only immutable values and fake providers.
 * Verifies Villagers-owned identity and request facts, thread admission, per-actor/global bounds,
 * stale correlation, that a replaced or absent character's request is dropped and only close
 * cancels one ({@code ActorMindSentRequestTest} covers what a dropped request then does),
 * explicit memory commitment, busy-only dialogue fallback, spend-cap admission and settlement, and
 * cleanup ownership even when provider close fails, without starting Paper, a local model, or HTTP
 * transport. What the service does for a caller with no conversation is {@code DetachedMindTest}'s.
 */
final class ActorMindServiceTest {
    private final ActorContextReader contexts = mock(ActorContextReader.class);
    private final CharacterMemoryRepository repository = mock(CharacterMemoryRepository.class);
    private final List<ActorMemoryEntry> persisted = new CopyOnWriteArrayList<>();
    private final DurableActorMemory memory = new DurableActorMemory(repository, 8, 8, 16, Clock.systemUTC());
    private final AtomicBoolean serverThread = new AtomicBoolean(true);
    private final Map<UUID, ApiResult<VillagerMindContext>> residents = new HashMap<>();
    private final AtomicInteger residentReads = new AtomicInteger();
    private final UUID actorId = UUID.randomUUID();
    private final UUID identity = UUID.randomUUID();

    @BeforeEach
    void existingActors() throws Exception {
        residents.put(actorId, ApiResult.success(resident(actorId, identity)));
        when(contexts.surroundings(any())).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Not captured in this test."));
        when(contexts.capture(any(ActorId.class))).thenAnswer(call -> {
            ActorSnapshot actor = mock(ActorSnapshot.class);
            when(actor.actorId()).thenReturn(call.getArgument(0));
            ActorContext context = mock(ActorContext.class);
            when(context.actor()).thenReturn(actor);
            return ApiResult.success(context);
        });
        when(repository.remember(any(ActorMemoryEntry.class), anyInt())).thenAnswer(call -> {
            persisted.add(call.getArgument(0));
            return MemoryWriteResult.ACCEPTED;
        });
        when(repository.recall(any(UUID.class), anyInt(), any())).thenAnswer(call -> persisted.reversed().stream()
                .filter(entry -> entry.memoryIdentity().equals(call.getArgument(0)))
                .limit((Integer) call.getArgument(1)).toList());
    }

    @AfterEach
    void closeMemoryWorker() throws Exception {
        memory.closeAsync().get(5, TimeUnit.SECONDS);
    }

    @Test
    void offThreadAdmissionDoesNotReadCoreOrInvokeModel() {
        LanguageModel model = mock(LanguageModel.class);
        ActorMindService service = service(model, 1);
        serverThread.set(false);

        assertEquals("server_thread_required", service.bind(actorId).code());
        assertEquals(0, memory.actorCount());
        assertEquals(0, residentReads.get());
        verifyNoInteractions(contexts, model);
    }

    @Test
    void missingCoreActorNeverAllocatesMemory() {
        when(contexts.capture(new ActorId(actorId))).thenReturn(ApiResult.failure(
                ApiOutcome.NOT_FOUND, "missing_actor", "No registered actor."));

        assertEquals("missing_actor", service(new DisabledLanguageModel(), 1).bind(actorId).code());
        assertEquals(0, memory.actorCount());
    }

    @Test
    void defaultDisabledProviderReturnsUnavailableWithoutWritingMemory() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        Binding binding = bind(service, actorId, identity);
        LanguageModelRequest request = request(actorId);

        LanguageModelResult result = service.generate(binding, request).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertTrue(result.matches(request));
        assertTrue(service.recall(binding, 8, Set.of()).join().isEmpty());
    }

    @Test
    void generationRequiresMainThreadAndMatchingActorBinding() {
        LanguageModel model = mock(LanguageModel.class);
        ActorMindService service = service(model, 1);
        Binding binding = bind(service, actorId, identity);
        assertThrows(IllegalArgumentException.class,
                () -> service.generate(binding, request(UUID.randomUUID())));
        serverThread.set(false);

        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(binding, request(actorId)).join().status());
        assertEquals("server_thread_required", service.capture(binding).code());
        verifyNoInteractions(model);
    }

    @Test
    void onePendingPerActorAndGlobalLimitRejectWithoutQueueing() {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> {
            calls.incrementAndGet();
            return backend;
        }, 1);
        Binding first = bind(service, actorId, identity);
        Binding second = bind(service, UUID.randomUUID(), UUID.randomUUID());
        LanguageModelRequest firstRequest = request(actorId);
        CompletableFuture<LanguageModelResult> accepted = service.generate(first, firstRequest);

        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(first, request(actorId)).join().status());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(second, request(second.actorId())).join().status());
        assertEquals(1, calls.get());
        assertFalse(accepted.isDone());
        backend.complete(LanguageModelResult.completed(firstRequest, "Hello."));
        assertEquals(LanguageModelResult.Status.COMPLETED, accepted.join().status());
        assertTrue(service.recall(first, 8, Set.of()).join().isEmpty());
    }

    @Test
    void rebindDropsTheOldGenerationAndRejectsLateMemory() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 1);
        Binding previous = bind(service, actorId, identity);
        LanguageModelRequest request = request(actorId);
        CompletableFuture<LanguageModelResult> pending = service.generate(previous, request);

        Binding replacement = bind(service, actorId, UUID.randomUUID());

        assertTrue(pending.isCancelled());
        assertFalse(backend.isDone());
        backend.complete(LanguageModelResult.completed(request, "Late old-identity output."));
        assertTrue(pending.isCancelled());
        assertFalse(service.isCurrent(previous));
        assertTrue(service.isCurrent(replacement));
        assertEquals(MemoryWriteResult.STALE_BINDING,
                service.remember(previous, source(), "Old memory.").join());
        assertTrue(service.recall(replacement, 8, Set.of()).join().isEmpty());
    }

    @Test
    void characterTransferToAnotherCoreActorDropsTheFormerActorsInference() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 1);
        Binding original = bind(service, actorId, identity);
        CompletableFuture<LanguageModelResult> pending = service.generate(original, request(actorId));

        Binding transferred = bind(service, UUID.randomUUID(), identity);

        assertTrue(pending.isCancelled());
        assertFalse(backend.isDone());
        assertFalse(service.isCurrent(original));
        assertTrue(service.isCurrent(transferred));
        assertEquals(1, memory.actorCount());
    }

    @Test
    void foreignCompletionAndProviderFailureNeverBecomeSpeech() {
        ActorMindService foreign = service(request -> CompletableFuture.completedFuture(
                LanguageModelResult.completed(request(UUID.randomUUID()), "Foreign actor speech.")), 1);
        Binding binding = bind(foreign, actorId, identity);
        LanguageModelRequest request = request(actorId);
        LanguageModelResult result = foreign.generate(binding, request).join();
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertTrue(result.matches(request));
        assertEquals("", result.text());

        ActorMindService failing = service(ignored -> {
            throw new IllegalStateException("Private prompt or backend detail");
        }, 1);
        Binding failedBinding = bind(failing, actorId, identity);
        LanguageModelResult failure = failing.generate(failedBinding, request).join();
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, failure.status());
        assertEquals("Language-model generation failed.", failure.reason());
    }

    @Test
    void memoryAdmissionRequiresMainThreadAndUnbindKeepsRowsForSameIdentity() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        Binding binding = bind(service, actorId, identity);
        serverThread.set(false);

        assertThrows(CompletionException.class,
                () -> service.remember(binding, source(), "Off-thread evidence.").join());
        assertThrows(CompletionException.class, () -> service.recall(binding, 1, Set.of()).join());
        assertTrue(persisted.isEmpty());
        serverThread.set(true);
        assertEquals(MemoryWriteResult.ACCEPTED,
                service.remember(binding, source(), "Observed rain.").join());
        assertEquals("Observed rain.", service.recall(binding, 1, Set.of()).join().getFirst().summary());
        assertTrue(service.unbind(binding));
        assertThrows(CompletionException.class, () -> service.recall(binding, 1, Set.of()).join());
        serverThread.set(true);
        Binding rebound = bind(service, actorId, identity);
        assertEquals("Observed rain.", service.recall(rebound, 1, Set.of()).join().getFirst().summary());
    }

    @Test
    void closeCancelsPendingAndPreservesDurableMemory() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 1);
        Binding binding = bind(service, actorId, identity);
        service.remember(binding, source(), "Observed rain.").join();
        CompletableFuture<LanguageModelResult> pending = service.generate(binding, request(actorId));

        service.close();
        service.close();

        assertTrue(pending.isCancelled());
        assertTrue(backend.isCancelled());
        assertEquals(0, memory.actorCount());
        assertFalse(service.isCurrent(binding));
        assertThrows(CompletionException.class, () -> service.recall(binding, 8, Set.of()).join());
        assertEquals(1, persisted.size());
        assertEquals("actor_mind_closed", service.bind(actorId).code());
    }

    @Test
    void repeatedCloseOwnsProviderAndRepositoryExactlyOnce() throws Exception {
        LanguageModel model = mock(LanguageModel.class);
        ActorMindService service = service(model, 1);

        service.close();
        service.close();
        service.closeAsync().get(5, TimeUnit.SECONDS);

        verify(model, times(1)).close();
        verify(repository, times(1)).close();
        assertEquals("actor_mind_closed", service.bind(actorId).code());
    }

    @Test
    void providerCloseFailureStillInvalidatesBindingsAndClosesRepository() throws Exception {
        LanguageModel model = mock(LanguageModel.class);
        IllegalStateException providerFailure = new IllegalStateException("Provider cleanup failed.");
        doThrow(providerFailure).when(model).close();
        ActorMindService service = service(model, 1);
        Binding binding = bind(service, actorId, identity);

        service.close();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> service.closeAsync().get(5, TimeUnit.SECONDS));
        service.close();

        assertSame(providerFailure, failure.getCause());
        verify(model, times(1)).close();
        verify(repository, times(1)).close();
        assertFalse(service.isCurrent(binding));
        assertEquals(0, memory.actorCount());
        assertEquals("actor_mind_closed", service.bind(actorId).code());
    }

    @Test
    void terminationWaitsForRepositoryAndPreservesBothCleanupFailures() {
        LanguageModel model = mock(LanguageModel.class);
        DurableActorMemory closingMemory = mock(DurableActorMemory.class);
        CompletableFuture<Void> repositoryCleanup = new CompletableFuture<>();
        when(closingMemory.closeAsync()).thenReturn(repositoryCleanup);
        IllegalStateException providerFailure = new IllegalStateException("Provider cleanup failed.");
        IllegalStateException repositoryFailure = new IllegalStateException("Repository cleanup failed.");
        doThrow(providerFailure).when(model).close();
        ActorMindService service = new ActorMindService(
                contexts, closingMemory, model, () -> true, 1, this::residentContext);

        CompletableFuture<Void> cleanup = service.closeAsync();

        assertFalse(cleanup.isDone());
        repositoryCleanup.completeExceptionally(repositoryFailure);
        CompletionException failure = assertThrows(CompletionException.class, cleanup::join);
        assertSame(providerFailure, failure.getCause());
        assertEquals(List.of(repositoryFailure), List.of(providerFailure.getSuppressed()));
        assertThrows(CompletionException.class, () -> service.closeAsync().join());
        verify(model, times(1)).close();
        verify(closingMemory, times(1)).closeAsync();
    }

    @Test
    void cancellingReturnedCloseFutureDoesNotCancelCleanupOrOtherObservers() {
        LanguageModel model = mock(LanguageModel.class);
        DurableActorMemory closingMemory = mock(DurableActorMemory.class);
        CompletableFuture<Void> repositoryCleanup = new CompletableFuture<>();
        when(closingMemory.closeAsync()).thenReturn(repositoryCleanup);
        ActorMindService service = new ActorMindService(
                contexts, closingMemory, model, () -> true, 1, this::residentContext);

        CompletableFuture<Void> abandoned = service.closeAsync();
        assertTrue(abandoned.cancel(true));
        CompletableFuture<Void> observed = service.closeAsync();

        assertFalse(repositoryCleanup.isCancelled());
        assertFalse(observed.isDone());
        repositoryCleanup.complete(null);
        observed.join();
        assertFalse(observed.isCancelled());
        verify(model, times(1)).close();
        verify(closingMemory, times(1)).closeAsync();
    }

    @Test
    void lateNonCooperativeCompletionsStayCancelledAfterIdentityReplacementAndClose() {
        NonCancellableFuture backend = new NonCancellableFuture();
        AtomicInteger calls = new AtomicInteger();
        ActorMindService service = service(request -> {
            calls.incrementAndGet();
            return backend;
        }, 1);
        Binding binding = bind(service, actorId, identity);
        LanguageModelRequest request = request(actorId);
        CompletableFuture<LanguageModelResult> pending = service.generate(binding, request);
        Binding replacement = bind(service, actorId, UUID.randomUUID());

        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(replacement, request(actorId)).join().status());
        Binding another = bind(service, UUID.randomUUID(), UUID.randomUUID());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(another, request(another.actorId())).join().status());
        assertEquals(1, calls.get());

        backend.complete(LanguageModelResult.completed(request, "Late old-identity output."));

        assertTrue(pending.isCancelled());
        assertTrue(service.recall(replacement, 8, Set.of()).join().isEmpty());
        NonCancellableFuture closeBackend = new NonCancellableFuture();
        ActorMindService closing = service(ignored -> closeBackend, 1);
        Binding closingBinding = bind(closing, actorId, replacement.memoryIdentity());
        LanguageModelRequest closingRequest = request(actorId);
        CompletableFuture<LanguageModelResult> closingPending = closing.generate(closingBinding, closingRequest);
        closing.close();
        closeBackend.complete(LanguageModelResult.completed(closingRequest, "Late closed output."));

        assertTrue(closingPending.isCancelled());
        assertEquals(0, memory.actorCount());
    }

    @Test
    void bindingUsesVillagersCharacterAndRejectsUnavailableOrForeignResidentFacts() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        Binding binding = service.bind(actorId).value().orElseThrow();
        assertEquals(identity, binding.memoryIdentity());
        assertEquals("Mara", service.captureResident(binding).value().orElseThrow().displayName());
        service.unbind(binding);
        residents.put(actorId, ApiResult.failure(ApiOutcome.UNAVAILABLE, "provider_disabled", "Unavailable."));

        assertEquals(ApiOutcome.UNAVAILABLE, service.bind(actorId).outcome());
        assertEquals(0, memory.actorCount());
        residents.put(actorId, ApiResult.success(resident(UUID.randomUUID(), identity)));
        assertEquals("villagers_resident_actor_mismatch", service.bind(actorId).code());
        assertEquals(0, memory.actorCount());
    }

    @Test
    void wrongCoreActorCannotAdmitVillagersCharacter() {
        ActorSnapshot foreignActor = mock(ActorSnapshot.class);
        when(foreignActor.actorId()).thenReturn(ActorId.random());
        ActorContext foreign = mock(ActorContext.class);
        when(foreign.actor()).thenReturn(foreignActor);
        when(contexts.capture(new ActorId(actorId))).thenReturn(ApiResult.success(foreign));

        assertEquals("core_actor_identity_mismatch",
                service(new DisabledLanguageModel(), 1).bind(actorId).code());
        assertEquals(0, memory.actorCount());
    }

    @Test
    void freshResidentCaptureInvalidatesReplacedCharacterAndDropsPendingGeneration() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(ignored -> backend, 1);
        Binding binding = bind(service, actorId, identity);
        CompletableFuture<LanguageModelResult> pending = service.generate(binding, request(actorId));
        residents.put(actorId, ApiResult.success(resident(actorId, UUID.randomUUID())));
        assertTrue(service.isCurrent(binding));

        assertEquals("villagers_character_changed", service.captureResident(binding).code());

        assertFalse(service.isCurrent(binding));
        assertTrue(pending.isCancelled());
        assertFalse(backend.isDone());
        assertEquals(0, memory.actorCount());
        assertEquals("stale_memory_binding", service.capture(binding).code());
    }

    @Test
    void transientResidentFailureBlocksNewWorkWithoutRetiringCurrentBinding() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        Binding binding = bind(service, actorId, identity);
        residents.put(actorId, ApiResult.failure(ApiOutcome.UNAVAILABLE, "provider_disabled", "Unavailable."));

        assertEquals(ApiOutcome.UNAVAILABLE, service.capture(binding).outcome());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                service.generate(binding, request(actorId)).join().status());
        assertThrows(CompletionException.class,
                () -> service.remember(binding, source(), "Unverified evidence.").join());
        assertThrows(CompletionException.class, () -> service.recall(binding, 1, Set.of()).join());
        assertTrue(service.isCurrent(binding));
        verifyNoInteractions(repository);
    }

    @Test
    void memoryAdmissionRejectsReplacementAndAbsentResidentBeforeStorage() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        Binding previous = bind(service, actorId, identity);
        UUID replacement = UUID.randomUUID();
        residents.put(actorId, ApiResult.success(resident(actorId, replacement)));

        assertEquals(MemoryWriteResult.STALE_BINDING,
                service.remember(previous, source(), "Old character evidence.").join());
        Binding current = service.bind(actorId).value().orElseThrow();
        residents.remove(actorId);
        assertThrows(CompletionException.class, () -> service.recall(current, 1, Set.of()).join());
        assertFalse(service.isCurrent(current));
        verifyNoInteractions(repository);
    }

    @Test
    void generationReceivesFreshResidentFactsAndSeparatesSuppliedContext() {
        AtomicReference<LanguageModelRequest> submitted = new AtomicReference<>();
        ActorMindService service = service(request -> {
            submitted.set(request);
            return CompletableFuture.completedFuture(LanguageModelResult.completed(request, "Hello."));
        }, 1);
        Binding binding = bind(service, actorId, identity);
        LanguageModelRequest request = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.DIALOGUE, "", "Caller supplied context", "Hello", 96);
        int readsBeforeGeneration = residentReads.get();

        assertTrue(service.generate(binding, request).join().matches(request));

        JsonObject context = JsonParser.parseString(submitted.get().context()).getAsJsonObject();
        assertEquals("Mara", context.getAsJsonObject("villagers_resident").get("name").getAsString());
        assertEquals("female", context.getAsJsonObject("villagers_resident").get("gender").getAsString());
        assertEquals("Caller supplied context", context.get("supplied_context").getAsString());
        assertEquals(readsBeforeGeneration + 1, residentReads.get());
        assertEquals("Caller supplied context", request.context());
    }

    @Test
    void nameQuestionSendsAuthoritativeBobToProviderAndReturnsItsResponseUnchanged() {
        AtomicReference<LanguageModelRequest> submitted = new AtomicReference<>();
        AtomicReference<LanguageModelResult> providerResult = new AtomicReference<>();
        ActorMindService service = service(request -> {
            submitted.set(request);
            LanguageModelResult result = LanguageModelResult.completed(request,
                    "Bob here. Good to meet you!");
            providerResult.set(result);
            return CompletableFuture.completedFuture(result);
        }, 1);
        residents.put(actorId, ApiResult.success(resident(actorId, identity, "Bob")));
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest request = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.DIALOGUE, "", "Your name is Alice.",
                "What is your name?", 96);

        LanguageModelResult result = service.generate(binding, request).join();

        JsonObject context = JsonParser.parseString(submitted.get().context()).getAsJsonObject();
        assertEquals("Bob", context.getAsJsonObject("villagers_resident").get("name").getAsString());
        assertEquals("Your name is Alice.", context.get("supplied_context").getAsString());
        assertEquals("What is your name?", submitted.get().input());
        assertSame(providerResult.get(), result);
        assertEquals("Bob here. Good to meet you!", result.text());
        assertTrue(result.matches(request));
        verifyNoInteractions(repository);
    }

    @Test
    void nameQuestionWithDisabledProviderStaysUnavailableWithoutPrewrittenReply() {
        ActorMindService service = service(new DisabledLanguageModel(), 1);
        residents.put(actorId, ApiResult.success(resident(actorId, identity, "Bob")));
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest request = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.DIALOGUE, "", "", "What is your name?", 96);

        LanguageModelResult result = service.generate(binding, request).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertEquals("", result.text());
        assertTrue(result.matches(request));
        verifyNoInteractions(repository);
    }

    @Test
    void busyNameFallbackUsesCapturedBobOnlyAfterProviderReportsQueueFull() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        ActorMindService service = service(request -> {
            calls.incrementAndGet();
            return backend;
        }, 1);
        residents.put(actorId, ApiResult.success(resident(actorId, identity, "Bob")));
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest request = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.DIALOGUE, "", "Your name is Alice.", "What is your name?", 96);

        CompletableFuture<LanguageModelResult> pending = service.generate(binding, request);
        assertEquals(1, calls.get());
        assertFalse(pending.isDone());
        int readsBeforeCompletion = residentReads.get();
        serverThread.set(false);
        backend.complete(LanguageModelResult.unavailable(request, "model_queue_full"));

        LanguageModelResult result = pending.join();
        assertEquals(LanguageModelResult.Status.BUSY_FALLBACK, result.status());
        assertEquals("I'm Bob. Give me a moment, please.", result.text());
        assertEquals("model_queue_full", result.reason());
        assertTrue(result.matches(request));
        assertEquals(readsBeforeCompletion, residentReads.get());
        verifyNoInteractions(repository);
    }

    @Test
    void busyOrdinaryDialogueUsesGenericFallbackButMemorySummaryRemainsUnavailable() {
        ActorMindService service = service(request -> CompletableFuture.completedFuture(
                LanguageModelResult.unavailable(request, "model_busy")), 1);
        Binding binding = bind(service, actorId, identity);

        LanguageModelResult dialogue = service.generate(binding, request(actorId)).join();
        LanguageModelRequest summaryRequest = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.MEMORY_SUMMARY, "", "", "What is your name?", 96);
        LanguageModelResult summary = service.generate(binding, summaryRequest).join();

        assertEquals(LanguageModelResult.Status.BUSY_FALLBACK, dialogue.status());
        assertEquals("Give me a moment, please.", dialogue.text());
        assertEquals("model_busy", dialogue.reason());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, summary.status());
        assertEquals("", summary.text());
        assertEquals("model_busy", summary.reason());
        verifyNoInteractions(repository);
    }

    @Test
    void replacementCancelsLateBusyResultWithoutInventingFallbackForEitherCharacter() {
        NonCancellableFuture backend = new NonCancellableFuture();
        ActorMindService service = service(ignored -> backend, 1);
        Binding original = bind(service, actorId, identity);
        LanguageModelRequest request = request(actorId);
        CompletableFuture<LanguageModelResult> pending = service.generate(original, request);
        residents.put(actorId, ApiResult.success(resident(actorId, UUID.randomUUID(), "Bob")));

        assertEquals("villagers_character_changed", service.captureResident(original).code());
        int readsBeforeCompletion = residentReads.get();
        backend.complete(LanguageModelResult.unavailable(request, "model_busy"));

        assertTrue(pending.isCancelled());
        assertFalse(service.isCurrent(original));
        assertEquals(readsBeforeCompletion, residentReads.get());
        verifyNoInteractions(repository);
    }

    @Test
    void groundingBudgetFailureDoesNotInvokeProvider() {
        LanguageModel model = mock(LanguageModel.class);
        ActorMindService service = service(model, 1);
        Binding binding = bind(service, actorId, identity);
        LanguageModelRequest request = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.DIALOGUE, "",
                "x".repeat(LanguageModelRequest.MAX_PROMPT_CHARACTERS - 1), "x", 96);

        LanguageModelResult result = service.generate(binding, request).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertEquals("Resident context exceeds the language-model request budget.", result.reason());
        verifyNoInteractions(model);
        assertTrue(service.isCurrent(binding));
    }

    @Test
    void aSpendCapRefusesTheRequestBeforeTheModelSeesIt() {
        LanguageModel model = mock(LanguageModel.class);
        ActorMindService service = service(model, 2, budget(1));
        Binding binding = bind(service, actorId, identity);
        UUID player = UUID.randomUUID();
        when(model.generate(any())).thenReturn(new CompletableFuture<>());

        assertFalse(service.generate(binding, request(actorId), Optional.of(player)).isDone());
        UUID secondActor = UUID.randomUUID();
        Binding second = bind(service, secondActor, UUID.randomUUID());
        LanguageModelResult refused = service.generate(second, request(secondActor), Optional.of(player)).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, refused.status());
        assertEquals("spend_player_rate", refused.reason());
        assertEquals(Optional.of("spend_player_rate"), service.spendRefusal(player, secondActor));
        assertTrue(service.spendRefusal(UUID.randomUUID(), secondActor).isEmpty());
        verify(model, times(1)).generate(any());
    }

    @Test
    void theProvidersResultSettlesTheSpendAndAFailedFutureIsChargedTheReservation() {
        List<List<SpendTotal>> saved = new CopyOnWriteArrayList<>();
        InferenceBudget metered = new InferenceBudget(SpendLimits.from(new MemoryConfiguration()), List.of(),
                ModelPricing.known("claude-haiku-5-5").orElseThrow(), intent -> 1_000, new com.google.gson.Gson()::toJson, Clock.systemUTC(), increments -> {
                    saved.add(increments);
                    return CompletableFuture.completedFuture(null);
                }, java.util.logging.Logger.getAnonymousLogger());
        CompletableFuture<LanguageModelResult> first = new CompletableFuture<>();
        CompletableFuture<LanguageModelResult> second = new CompletableFuture<>();
        LanguageModel model = mock(LanguageModel.class);
        when(model.generate(any())).thenReturn(first).thenReturn(second);
        ActorMindService service = service(model, 2, metered);
        Binding binding = bind(service, actorId, identity);
        UUID player = UUID.randomUUID();

        LanguageModelRequest request = request(actorId);
        CompletableFuture<LanguageModelResult> measured = service.generate(binding, request, Optional.of(player));
        ArgumentCaptor<LanguageModelRequest> grounded = ArgumentCaptor.forClass(LanguageModelRequest.class);
        verify(model).generate(grounded.capture());
        first.complete(LanguageModelResult.completed(grounded.getValue(), "Hello.")
                .withUsage(ModelUsage.measured(1_000, 20, 0, 0)));
        assertEquals("Hello.", measured.join().text());
        assertEquals(1_000 * 100L + 20 * 500L, saved.getFirst().getFirst().nanoUsd());
        assertEquals(player, saved.getFirst().getFirst().scopeId());

        service.generate(binding, request(actorId), Optional.of(player));
        second.completeExceptionally(new IllegalStateException("transport lost"));
        assertEquals(2, saved.size());
        assertTrue(saved.get(1).getFirst().nanoUsd() >= 1_000 * 500L,
                "An unknown outcome costs the reserved output ceiling, never nothing.");
        assertTrue(service.describeSpend(Optional.of(player)).get(1).contains("(2 requests)"));
    }

    @Test
    void aRequestThatNeverReachesAProviderIsNotCharged() {
        ActorMindService service = service(new DisabledLanguageModel(), 1, budget(60));
        Binding binding = bind(service, actorId, identity);
        UUID player = UUID.randomUUID();

        // The disabled provider answers without sending anything.
        service.generate(binding, request(actorId), Optional.of(player)).join();

        assertTrue(service.describeSpend(Optional.of(player)).get(1).contains("today (0 requests)"));
    }

    /** Default dollar caps with this many requests a minute for a player. */
    private static InferenceBudget budget(int playerRequestsPerMinute) {
        SpendLimits defaults = SpendLimits.from(new MemoryConfiguration());
        return new InferenceBudget(new SpendLimits(defaults.server(), new SpendLimits.Limit(
                defaults.player().monthlyNanoUsd(), defaults.player().dailyNanoUsd(), playerRequestsPerMinute),
                defaults.actor(), false), List.of(), ModelPricing.known("claude-haiku-5-5").orElseThrow(),
                intent -> 1_000, new com.google.gson.Gson()::toJson, Clock.systemUTC(), increments -> CompletableFuture.completedFuture(null),
                java.util.logging.Logger.getAnonymousLogger());
    }

    private ActorMindService service(LanguageModel model, int capacity, InferenceBudget budget) {
        return new ActorMindService(contexts, memory, model, serverThread::get, capacity,
                this::residentContext, budget);
    }

    private ActorMindService service(LanguageModel model, int capacity) {
        return new ActorMindService(contexts, memory, model, serverThread::get, capacity,
                this::residentContext);
    }

    private Binding bind(ActorMindService service, UUID actor, UUID memoryIdentity) {
        residents.put(actor, ApiResult.success(resident(actor, memoryIdentity)));
        return service.bind(actor).value().orElseThrow();
    }

    private ApiResult<VillagerMindContext> residentContext(UUID actor) {
        residentReads.incrementAndGet();
        return residents.getOrDefault(actor, ApiResult.failure(
                ApiOutcome.NOT_FOUND, "villagers_resident_not_found", "No recorded resident."));
    }

    private static VillagerMindContext resident(UUID actor, UUID character) {
        return resident(actor, character, "Mara");
    }

    private static VillagerMindContext resident(UUID actor, UUID character, String name) {
        return new VillagerMindContext(actor, character, name, "stone_mason", "female",
                "village-west", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    }

    private static LanguageModelRequest request(UUID actor) {
        return new LanguageModelRequest(actor, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "", "Hello", 96);
    }

    private static ActorMemorySource source() {
        return new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, Instant.EPOCH);
    }

    /** Fake provider that refuses cancellation so lifecycle tests can deliver late output. */
    private static final class NonCancellableFuture extends CompletableFuture<LanguageModelResult> {
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }
    }
}
