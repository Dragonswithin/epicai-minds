package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.runtime.budget.SpendTotal;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link DetachedMind}, what {@link ActorMindService} does for a caller that holds no
 * conversation: that a request made outside any conversation is dropped by no talk, is charged to
 * its actor, the server and the player it is made for, shares the service's one total, is never
 * dialogue, needs the server thread and is cut short only by close; that what a body senses is read
 * on the server thread without a binding; and that the memory reads and writes of an attributed
 * character reach the memory owner until the service closes and fail after. Fake providers hand
 * back futures the test completes itself; the repository and memory owner are mocks or a real
 * owner over a mock repository, and no Paper, model or transport is started.
 */
final class DetachedMindTest {
    private final ActorContextReader contexts = mock(ActorContextReader.class);
    private final DurableActorMemory memory =
            new DurableActorMemory(mock(CharacterMemoryRepository.class), 8, 8, 16, Clock.systemUTC());
    private final AtomicBoolean serverThread = new AtomicBoolean(true);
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
    void aDetachedRequestBelongsToNoConversationSoUnbindingDoesNotDropIt() {
        List<List<SpendTotal>> saved = new CopyOnWriteArrayList<>();
        InferenceBudget metered = new InferenceBudget(SpendLimits.from(new MemoryConfiguration()), List.of(),
                ModelPricing.known("claude-haiku-5-5").orElseThrow(), intent -> 1_000, new com.google.gson.Gson()::toJson, Clock.systemUTC(), increments -> {
                    saved.add(increments);
                    return CompletableFuture.completedFuture(null);
                }, java.util.logging.Logger.getAnonymousLogger());
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 2, metered);
        Binding binding = service.bind(actorId).value().orElseThrow();
        LanguageModelRequest sheet = sheetRequest();

        CompletableFuture<LanguageModelResult> written = service.detached().generateDetached(sheet);
        service.unbind(binding);

        assertFalse(written.isDone(), "the talk ended; the sheet is still being written");
        backend.complete(LanguageModelResult.completed(sheet, "{}").withUsage(ModelUsage.measured(1_000, 20, 0, 0)));
        assertEquals(LanguageModelResult.Status.COMPLETED, written.join().status());
        assertEquals(1_000 * 100L + 20 * 500L, saved.getFirst().getFirst().nanoUsd());
        assertEquals(SpendTotal.Scope.ACTOR, saved.getFirst().getFirst().scope(), "charged to its actor, and to no player");
    }

    @Test
    void aDetachedRequestMadeForAPlayerIsChargedToThatPlayerTooAndRefusedByTheirCap() {
        List<List<SpendTotal>> saved = new CopyOnWriteArrayList<>();
        MemoryConfiguration caps = new MemoryConfiguration();
        caps.set("budget.player.requests-per-minute", 1);
        InferenceBudget metered = new InferenceBudget(SpendLimits.from(caps), List.of(),
                ModelPricing.known("claude-haiku-5-5").orElseThrow(), intent -> 1_000, new com.google.gson.Gson()::toJson,
                Clock.fixed(Instant.parse("2026-11-10T12:00:30Z"), ZoneOffset.UTC), increments -> {
                    saved.add(increments);
                    return CompletableFuture.completedFuture(null);
                }, java.util.logging.Logger.getAnonymousLogger());
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        DetachedMind detached = service(request -> backend, 4, metered).detached();
        UUID player = UUID.randomUUID();
        LanguageModelRequest memory = new LanguageModelRequest(actorId, UUID.randomUUID(),
                LanguageModelRequest.Intent.CONVERSATION_MEMORY, "Remember the talk.", "", "{\"turns\":[]}", 512);

        CompletableFuture<LanguageModelResult> remembered = detached.generateDetached(memory, Optional.of(player));
        backend.complete(LanguageModelResult.completed(memory, "{\"memories\":[]}")
                .withUsage(ModelUsage.measured(1_000, 20, 0, 0)));

        assertEquals(LanguageModelResult.Status.COMPLETED, remembered.join().status());
        assertTrue(saved.getFirst().stream().anyMatch(total -> total.scope() == SpendTotal.Scope.PLAYER
                && total.scopeId().equals(player) && total.nanoUsd() == 1_000 * 100L + 20 * 500L),
                "charged to the player whose conversation it remembers");
        assertTrue(saved.getFirst().stream().anyMatch(total -> total.scope() == SpendTotal.Scope.ACTOR
                && total.scopeId().equals(actorId)));
        assertEquals("spend_player_rate", detached.generateDetached(memory, Optional.of(player)).join().reason(),
                "the player's own cap bounds it");
        assertEquals(Optional.empty(), detached.spendRefusal(actorId), "a request made for no player is not");
        assertEquals(LanguageModelResult.Status.COMPLETED,
                detached.generateDetached(memory, Optional.of(UUID.randomUUID())).join().status());
    }

    @Test
    void aDetachedRequestCountsTowardTheTotalIsNeverDialogueAndNeedsTheServerThread() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 1, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();

        CompletableFuture<LanguageModelResult> written = service.detached().generateDetached(sheetRequest());
        assertEquals("Generation capacity is exhausted.", service.generate(binding, request()).join().reason());
        assertEquals("Generation capacity is exhausted.",
                service.detached().generateDetached(sheetRequest()).join().reason());
        assertThrows(IllegalArgumentException.class, () -> service.detached().generateDetached(request()));

        backend.completeExceptionally(new IllegalStateException("transport lost"));
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, written.join().status());
        assertEquals(LanguageModelResult.Status.COMPLETED, service(request -> CompletableFuture.completedFuture(
                LanguageModelResult.completed(request, "{}")), 1, InferenceBudget.unmetered())
                .detached().generateDetached(sheetRequest()).join().status());

        ActorMindService offThread = new ActorMindService(contexts, memory, request -> backend, () -> false, 1,
                actor -> ApiResult.failure(ApiOutcome.NOT_FOUND, "none", "None."), InferenceBudget.unmetered());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE,
                offThread.detached().generateDetached(sheetRequest()).join().status());
    }

    @Test
    void aBoundRequestStillOutTakesThePlaceADetachedOneWouldNeed() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = service(request -> backend, 1, InferenceBudget.unmetered());
        Binding binding = service.bind(actorId).value().orElseThrow();

        assertFalse(service.generate(binding, request()).isDone());

        assertEquals("Generation capacity is exhausted.",
                service.detached().generateDetached(sheetRequest()).join().reason());
    }

    @Test
    void closingCutsADetachedRequestShort() {
        CompletableFuture<LanguageModelResult> backend = new CompletableFuture<>();
        ActorMindService service = new ActorMindService(contexts, mock(DurableActorMemory.class), request -> backend,
                () -> true, 2, actor -> ApiResult.failure(ApiOutcome.NOT_FOUND, "none", "None."),
                InferenceBudget.unmetered());
        CompletableFuture<LanguageModelResult> written = service.detached().generateDetached(sheetRequest());

        service.close();

        assertTrue(backend.isCancelled());
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, written.join().status());
        assertEquals("Actor mind service is closed.",
                service.detached().generateDetached(sheetRequest()).join().reason());
    }

    @Test
    void whatABodySensesIsReadOnTheServerThreadWithoutAConversation() {
        DetachedMind detached = service(request -> new CompletableFuture<>(), 1, InferenceBudget.unmetered())
                .detached();
        ActorSnapshot actor = mock(ActorSnapshot.class);
        when(actor.actorId()).thenReturn(new ActorId(actorId));
        when(contexts.capture(new ActorId(actorId))).thenReturn(ApiResult.success(new ActorContext(actor,
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "physical_unavailable", "Not read."),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "hunger_unavailable", "Not read."), ApiResult.failure(ApiOutcome.UNAVAILABLE, "not_captured", "No atomic capture supplied."))));

        JsonObject observed = detached.observedNow(actorId).orElseThrow();

        assertEquals("physical_unavailable", observed.getAsJsonObject("condition").get("unknown").getAsString());
        assertEquals("surroundings_not_captured", observed.getAsJsonObject("surroundings").get("unknown").getAsString());
        assertEquals(0, memory.actorCount(), "no binding is taken for it");
        serverThread.set(false);
        assertEquals(Optional.empty(), detached.observedNow(actorId), "never read off the server thread");
        serverThread.set(true);
        when(contexts.capture(new ActorId(actorId))).thenReturn(ApiResult.failure(
                ApiOutcome.NOT_FOUND, "missing_actor", "No registered actor."));
        assertEquals(Optional.empty(), detached.observedNow(actorId));
    }

    @Test
    void anAttributedCharactersMemoryIsReadAndWrittenWithoutABindingUntilTheServiceCloses() {
        DurableActorMemory owned = mock(DurableActorMemory.class);
        when(owned.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        ActorMindService service = new ActorMindService(contexts, owned, request -> new CompletableFuture<>(),
                serverThread::get, 1, actor -> ApiResult.failure(ApiOutcome.NOT_FOUND, "none", "None."),
                InferenceBudget.unmetered());
        DetachedMind detached = service.detached();
        ActorMemorySource source = new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT,
                Instant.EPOCH);
        UUID player = UUID.randomUUID();
        IngestionCursor cursor = new IngestionCursor(UUID.randomUUID(), 7);
        CompletableFuture<MemoryWriteResult> accepted = CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        CompletableFuture<List<ActorMemoryEntry>> recalled = CompletableFuture.completedFuture(List.of());
        CompletableFuture<Optional<IngestionCursor>> loaded = CompletableFuture.completedFuture(Optional.of(cursor));
        CompletableFuture<Void> stored = CompletableFuture.completedFuture(null);
        when(owned.rememberObserved(actorId, identity, source, "Saw it.", Optional.of(player), Optional.of("trade")))
                .thenReturn(accepted);
        when(owned.rememberConversation(actorId, identity, source, "Talked.", player, "work", true, java.util.Optional.empty()))
                .thenReturn(accepted);
        when(owned.recallCharacter(identity, 4, Set.of(player))).thenReturn(recalled);
        when(owned.loadCursor("core-events")).thenReturn(loaded);
        when(owned.saveCursor("core-events", cursor)).thenReturn(stored);

        assertSame(accepted, detached.rememberObserved(actorId, identity, source, "Saw it.", Optional.of(player),
                Optional.of("trade")));
        assertSame(accepted, detached.rememberConversation(actorId, identity, source, "Talked.", player, "work", true, java.util.Optional.empty()));
        assertSame(recalled, detached.recallCharacter(identity, 4, Set.of(player)));
        assertSame(loaded, detached.loadCursor("core-events"));
        assertSame(stored, detached.saveCursor("core-events", cursor));

        service.close();
        assertTrue(detached.rememberObserved(actorId, identity, source, "Saw it.", Optional.empty(), Optional.empty())
                .isCompletedExceptionally());
        assertTrue(detached.rememberConversation(actorId, identity, source, "Talked.", player, "work", false, java.util.Optional.empty())
                .isCompletedExceptionally());
        assertTrue(detached.recallCharacter(identity, 4, Set.of()).isCompletedExceptionally());
        assertTrue(detached.loadCursor("core-events").isCompletedExceptionally());
        assertTrue(detached.saveCursor("core-events", cursor).isCompletedExceptionally());
        verify(owned).recallCharacter(identity, 4, Set.of(player));
        verify(owned).loadCursor("core-events");
    }

    private LanguageModelRequest sheetRequest() {
        return new LanguageModelRequest(actorId, UUID.randomUUID(), LanguageModelRequest.Intent.PERSONA,
                "Write the sheet.", "{}", "Write it.", 1_024);
    }

    private ActorMindService service(LanguageModel model, int capacity, InferenceBudget budget) {
        return new ActorMindService(contexts, memory, model, serverThread::get, capacity,
                actor -> ApiResult.success(new VillagerMindContext(actor, identity, "Mara", "stone_mason", "female",
                        "village-west", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed")), budget);
    }

    private LanguageModelRequest request() {
        return new LanguageModelRequest(actorId, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "", "Hello", 96);
    }
}
