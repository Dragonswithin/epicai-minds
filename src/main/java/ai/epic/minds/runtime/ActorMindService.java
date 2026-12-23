package ai.epic.minds.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.LanguageModelState;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.MemoryStorageState;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendRefusal;
import ai.epic.minds.runtime.budget.SpendReport;
import ai.epic.minds.runtime.dialogue.ObservedBodyContext;
import ai.epic.minds.runtime.dialogue.PlayerDialogueGrounding;
import ai.epic.minds.runtime.dialogue.PlayerDialoguePrompt;
import ai.epic.minds.runtime.villagers.BusyDialogueFallback;
import ai.epic.minds.runtime.villagers.ResidentPromptContext;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Coordinates existing Core actors' optional language generation and durable character memory for
 * a caller that holds a conversation with a character through a memory binding, and owns the
 * lifecycle that every request and memory operation of the plugin shares.
 *
 * <p>Binding, context capture, generation and memory admission require the Paper server thread;
 * {@link ActorContextReader} owns live Core reads, and the supplied resident-context reader owns
 * Villagers reads. Character identity and persona facts come only from that reader. An opaque
 * binding associates the Core actor with the captured Villagers character. Replacement or absence
 * detected on a fresh read invalidates the binding and drops its pending generation; transient
 * unavailable evidence rejects the operation without retiring the character. This service never
 * creates, moves, schedules, adopts, or removes a Core actor or publishes generated text automatically.
 *
 * <p>At most one dialogue generation per actor and {@code maxPendingRequests} requests in total
 * are admitted; there is no waiting queue or owned executor. Only dialogue takes the actor's
 * dialogue place, so a line is answered while another kind of request for that actor is still out.
 * A cache pre-warm ({@link #prewarmDialogue}) takes no dialogue place either: a line said while one
 * is out is answered at once, and a pre-warm is refused while a turn for that actor is out.
 * The {@link LanguageModel} must return promptly and own its transport cancellation.
 *
 * <p>A request the provider has been given is paid for whatever becomes of it, and one cut short
 * has no known cost and is charged its reserved worst case. So nothing but {@link #close} cuts one
 * short. When its binding is retired or replaced, or the caller cancels the returned future, the
 * request is only dropped: the caller's future is cancelled and no result is delivered, while the
 * provider future runs out and settles the spend at what it really cost. A dropped request stops
 * counting as the actor's dialogue at once and keeps its place in {@code maxPendingRequests} until
 * the provider future ends. Completion validates correlation and the captured binding. A
 * consumer must call {@link #captureResident(Binding)} on the server thread before later
 * publication or use; {@link #isCurrent(Binding)} is only a process-local
 * token check and cannot discover an external Villagers replacement. Generated memory remains a
 * proposal until a caller validates provenance and explicitly calls {@link #remember}.
 * Only an explicit provider-busy dialogue result may become a labelled canned fallback using
 * that request's immutable resident snapshot; successful generation and other failures pass through.
 * Both generated and fallback text remain unpublished proposals.
 * Player dialogue also reads the body's surroundings through {@link ActorContextReader#surroundings}
 * and grounds them as {@link ObservedBodyContext}, captured in the same server-thread call, with
 * each visible player called only what the prompt says its character knows them as.
 * Player dialogue fits whole history against the same fresh resident snapshot used for submission;
 * mandatory identity and input remain intact, and generic requests retain their fixed context.
 *
 * <p>Every request first takes an {@link InferenceBudget} admission for the player it is made for
 * and its actor, and is refused with that cap's {@code spend_} code when none is granted. The
 * admission is released when the request never reaches the provider and settled with the
 * provider's own result otherwise, including a failed one or one cancelled by close, whose cost is unknown.
 * {@link #spendRefusal} lets a consumer decline before doing any work. Closing saves pending spend
 * before the memory owner closes.
 *
 * <p>What is done for a caller that holds no conversation (a request that belongs to none, such as
 * the writing of a character sheet or the remembering of a conversation that has ended, the read of
 * what a body senses, and the memory reads and writes of a character the caller attributed) is
 * {@link DetachedMind}'s, reached through {@link #detached()}. It takes no binding, but it is part
 * of this service's lifecycle: its requests share {@code maxPendingRequests}, the provider and the
 * spend caps, its state is guarded by this service's monitor, and {@link #close} refuses its later
 * requests and memory operations and cuts short its requests still out.
 *
 * <p>Memory operations return futures and use {@link DurableActorMemory}'s bounded I/O owner;
 * JDBC never runs on the caller thread or under this service's monitor. A write that has started
 * can durably commit to its original character after rebinding, never to the replacement.
 * Closing cancels inference, provider requests included, and starts asynchronous repository cleanup
 * without deleting memories.
 * {@link #closeAsync()} reports cancellation, provider and repository cleanup failures only after
 * every owner has been given its cleanup opportunity; cancelling a returned future does not cancel
 * cleanup or hide its outcome from later callers.
 * This service owns provider and memory lifecycles, delegating their executors/transports to
 * those owners. It logs no raw context and never manages a model process. {@link #state} gathers
 * what the two and this service's own bound report of themselves, and {@link #spendReport} and
 * {@link #explainSpend} are the budget's answers; none of them sends, changes or logs anything.
 *
 * <p>Memory futures normally complete on the storage worker, while immediate failures may complete
 * on the caller's thread. Dispatch further service admission and live Paper access back to the
 * server thread, and compose futures without blocking. Never block a completion handler waiting
 * for another memory or close future: that work needs the same storage worker.
 */
public final class ActorMindService implements AutoCloseable {
    private final ActorContextReader contexts;
    private final DurableActorMemory memory;
    private final LanguageModel model;
    private final BooleanSupplier serverThread;
    private final Function<UUID, ApiResult<VillagerMindContext>> residentContexts;
    private final int maxPendingRequests;
    private final InferenceBudget budget;
    private final ai.epic.minds.runtime.dialogue.ReplyLength replyLength;
    /** Every request whose provider future has not ended, dropped ones included. Guarded by this. */
    private final Set<PendingGeneration> pending = new HashSet<>();
    private final DetachedMind detached;
    private final CompletableFuture<Void> termination = new CompletableFuture<>();
    private boolean closed;

    /** A service that meters nothing: every request is admitted and costs nothing. */
    public ActorMindService(
            ActorContextReader contexts,
            DurableActorMemory memory,
            LanguageModel model,
            BooleanSupplier serverThread,
            int maxPendingRequests,
            Function<UUID, ApiResult<VillagerMindContext>> residentContexts
    ) {
        this(contexts, memory, model, serverThread, maxPendingRequests, residentContexts, InferenceBudget.unmetered());
    }

    /** Takes provider and memory lifecycle ownership; construction performs no Core or model call. */
    public ActorMindService(
            ActorContextReader contexts,
            DurableActorMemory memory,
            LanguageModel model,
            BooleanSupplier serverThread,
            int maxPendingRequests,
            Function<UUID, ApiResult<VillagerMindContext>> residentContexts,
            InferenceBudget budget
    ) {
        this(contexts, memory, model, serverThread, maxPendingRequests, residentContexts, budget,
                ai.epic.minds.runtime.dialogue.ReplyLength.DEFAULT);
    }

    /** One immutable runtime reply target; provider/memory ownership and spend admission stay unchanged. */
    public ActorMindService(ActorContextReader contexts, DurableActorMemory memory, LanguageModel model,
            BooleanSupplier serverThread, int maxPendingRequests,
            Function<UUID, ApiResult<VillagerMindContext>> residentContexts, InferenceBudget budget,
            ai.epic.minds.runtime.dialogue.ReplyLength replyLength) {
        this.replyLength = Objects.requireNonNull(replyLength, "replyLength");
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.model = Objects.requireNonNull(model, "model");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.residentContexts = Objects.requireNonNull(residentContexts, "residentContexts");
        if (maxPendingRequests < 1) {
            throw new IllegalArgumentException("maxPendingRequests must be positive.");
        }
        this.maxPendingRequests = maxPendingRequests;
        this.budget = Objects.requireNonNull(budget, "budget");
        this.detached = new DetachedMind(this, contexts, memory, model, serverThread, budget);
    }

    /** What this service does for a caller that holds no conversation; the same instance on every call. */
    public DetachedMind detached() {
        return detached;
    }

    /** Resolves Villagers character identity and validates Core before admitting its memory binding. */
    public ApiResult<Binding> bind(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (!serverThread.getAsBoolean()) {
            return threadRequired();
        }
        synchronized (this) {
            if (closed) {
                return closedResult();
            }
        }
        ApiResult<VillagerMindContext> resident = readResident(actorId);
        if (!resident.succeeded()) {
            return failureOf(resident);
        }
        ApiResult<ActorContext> captured = readCore(actorId);
        if (!captured.succeeded()) {
            return failureOf(captured);
        }
        Binding binding;
        List<PendingGeneration> replaced;
        synchronized (this) {
            if (closed) {
                return closedResult();
            }
            try {
                binding = memory.bind(actorId, resident.value().orElseThrow().characterId());
            } catch (IllegalStateException exception) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "memory_binding_unavailable",
                        "Actor memory cannot admit the requested binding.");
            }
            replaced = pending.stream()
                    .filter(generation -> !memory.isCurrent(generation.binding)).toList();
        }
        replaced.forEach(ActorMindService::drop);
        return ApiResult.success(binding);
    }

    /** Reads fresh Villagers identity; confirmed absence/replacement invalidates this exact token. */
    public ApiResult<VillagerMindContext> captureResident(Binding binding) {
        Objects.requireNonNull(binding, "binding");
        if (!serverThread.getAsBoolean()) {
            return threadRequired();
        }
        if (!isCurrent(binding)) {
            return staleBinding();
        }
        ApiResult<VillagerMindContext> captured = readResident(binding.actorId());
        if (!captured.succeeded()) {
            if (captured.outcome() == ApiOutcome.NOT_FOUND) {
                unbind(binding);
            }
            return captured;
        }
        if (!binding.memoryIdentity().equals(captured.value().orElseThrow().characterId())) {
            unbind(binding);
            return ApiResult.failure(ApiOutcome.CONFLICT, "villagers_character_changed",
                    "The Villagers character no longer matches this memory binding.");
        }
        return isCurrent(binding) ? captured : staleBinding();
    }

    /** Reads Core evidence after a fresh Villagers identity check, without retaining either snapshot. */
    public ApiResult<ActorContext> capture(Binding binding) {
        ApiResult<VillagerMindContext> resident = captureResident(binding);
        if (!resident.succeeded()) {
            return failureOf(resident);
        }
        ApiResult<ActorContext> captured = readCore(binding.actorId());
        return isCurrent(binding) ? captured : staleBinding();
    }

    /**
     * Submits one bounded request for a current existing actor; unavailable admission is explicit.
     * The result remains unpublished, and memory summaries are never automatically committed.
     * The request is charged to its actor and the server only.
     */
    public CompletableFuture<LanguageModelResult> generate(
            Binding binding,
            LanguageModelRequest request
    ) {
        return generate(binding, request, Optional.empty());
    }

    /**
     * As {@link #generate(Binding, LanguageModelRequest)}, also charged to the player it is made for.
     *
     * @param onBehalfOf the player whose spend caps the request counts against, when there is one
     */
    public CompletableFuture<LanguageModelResult> generate(
            Binding binding, LanguageModelRequest request, Optional<UUID> onBehalfOf) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(onBehalfOf, "onBehalfOf");
        if (!binding.actorId().equals(request.actorId())) {
            throw new IllegalArgumentException("Language-model request belongs to a different actor.");
        }
        return generateWithResident(binding, request.requestId(), request.intent(), onBehalfOf,
                (resident, ignored) -> ResidentPromptContext.ground(request, resident));
    }

    /**
     * The spend cap that would refuse a request for this player and actor now, as a
     * {@code spend_<scope>_<rate|day|month>} code, or empty when one would be admitted. A consumer
     * asks before starting a turn so it can tell the player why; admission is still decided at
     * {@link #generate}. Safe from any thread.
     */
    public Optional<String> spendRefusal(UUID playerId, UUID actorId) {
        return budget.refusal(Optional.of(Objects.requireNonNull(playerId, "playerId")),
                Objects.requireNonNull(actorId, "actorId"));
    }

    /**
     * How far spend is stepped down now for this player, or for the server when none is named
     * ({@link ai.epic.minds.runtime.budget.SpendPacing}): 0 on pace or with pacing off, up to 5.
     */
    public int pacingStep(Optional<UUID> player) {
        return budget.step(Objects.requireNonNull(player, "player"));
    }

    /** Spend against the caps as plain operator lines, with the named player's own line when one is given. */
    public List<String> describeSpend(Optional<UUID> player) {
        return budget.describe(Objects.requireNonNull(player, "player"));
    }

    /** The figures {@link #describeSpend} words, for a caller that wants them as numbers. Changes and logs nothing. */
    public SpendReport spendReport(Optional<UUID> player) {
        return budget.report(Objects.requireNonNull(player, "player"));
    }

    /** As {@link #spendRefusal}, with the rule that refuses, what it saw and when it clears. Changes and logs nothing. */
    public Optional<SpendRefusal> explainSpend(UUID playerId, UUID actorId) {
        return budget.explain(Optional.of(Objects.requireNonNull(playerId, "playerId")),
                Objects.requireNonNull(actorId, "actorId"));
    }

    /**
     * What this service and the owners under it are doing at one moment.
     *
     * @param pendingRequests model requests out or dropped and still running, bound and detached together
     * @param maxPendingRequests the most of them; a further request is refused before it reaches a provider
     * @param models each configured model's own state ({@link LanguageModel#states}); empty without a provider
     * @param storage the memory storage worker's state
     */
    public record State(int pendingRequests, int maxPendingRequests, boolean closed, List<LanguageModelState> models,
                        MemoryStorageState storage) {
        public State {
            models = List.copyOf(models);
            Objects.requireNonNull(storage, "storage");
        }
    }

    /** What is under way now, from the owners' own records: no provider and no database is asked. Any thread. */
    public State state() {
        int requests;
        boolean ended;
        synchronized (this) {
            requests = outstanding();
            ended = closed;
        }
        return new State(requests, maxPendingRequests, ended, model.states(), memory.state());
    }

    /** Fits immutable dialogue sources after fresh live reads, then uses the shared generation lifecycle. */
    public CompletableFuture<LanguageModelResult> generateDialogue(Binding binding, PlayerDialoguePrompt prompt) {
        return dialogue(binding, prompt, false);
    }

    /**
     * Sends the request {@link #generateDialogue} would make for this prompt only to write the prompt
     * cache ({@link LanguageModelRequest#prewarm}), charged like a turn to the prompt's player, the
     * actor and the server. Its result carries no reply and must not be shown or remembered.
     */
    public CompletableFuture<LanguageModelResult> prewarmDialogue(Binding binding, PlayerDialoguePrompt prompt) {
        return dialogue(binding, prompt, true);
    }

    private CompletableFuture<LanguageModelResult> dialogue(Binding binding, PlayerDialoguePrompt prompt, boolean prewarm) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(prompt, "prompt");
        if (binding != prompt.binding()) {
            throw new IllegalArgumentException("Dialogue prompt belongs to a different memory binding.");
        }
        // From pacing's length step a turn is asked with a smaller prompt: input is most of its cost.
        PlayerDialoguePrompt asked = budget.step(Optional.of(prompt.playerId()))
                >= ai.epic.minds.runtime.budget.SpendPacing.LENGTH ? prompt.lean() : prompt;
        return generateWithResident(binding, prompt.turnId(), LanguageModelRequest.Intent.DIALOGUE,
                Optional.of(prompt.playerId()),
                (resident, core) -> {
                    var observed = ObservedBodyContext.of(core,
                            contexts.surroundings(core.actor().actorId()), asked.playerNames());
                    observed.add("policy_intent", resident.policyIntent().project(resident.characterId(), core));
                    LanguageModelRequest grounded = PlayerDialogueGrounding.ground(asked, resident, observed,
                            request -> budget.fits(Optional.of(prompt.playerId()), binding.actorId(), request), replyLength);
                    return prewarm ? grounded.asPrewarm() : grounded;
                });
    }

    private CompletableFuture<LanguageModelResult> generateWithResident(
            Binding binding, UUID requestId, LanguageModelRequest.Intent intent, Optional<UUID> onBehalfOf,
            BiFunction<VillagerMindContext, ActorContext, LanguageModelRequest> prepare) {
        if (!serverThread.getAsBoolean()) {
            return unavailable(binding, requestId, intent, "Generation initiation requires the Paper server thread.");
        }
        ApiResult<VillagerMindContext> resident = captureResident(binding);
        if (!resident.succeeded()) {
            return unavailable(binding, requestId, intent, "Villagers character context is unavailable for generation.");
        }
        ApiResult<ActorContext> captured = readCore(binding.actorId());
        if (!captured.succeeded()) {
            return unavailable(binding, requestId, intent, "Actor context is unavailable for generation.");
        }
        LanguageModelRequest grounded;
        try {
            grounded = prepare.apply(resident.value().orElseThrow(), captured.value().orElseThrow());
        } catch (IllegalArgumentException failure) {
            return unavailable(binding, requestId, intent, "Resident context exceeds the language-model request budget.");
        }
        InferenceBudget.Admission spend = budget.admit(onBehalfOf, binding.actorId(), grounded);
        if (!spend.granted()) {
            return unavailable(binding, requestId, intent, spend.refusal().orElseThrow());
        }
        PendingGeneration admitted = new PendingGeneration(binding, grounded, resident.value().orElseThrow());
        synchronized (this) {
            String reason = admissionFailure(binding, grounded);
            if (reason != null) {
                spend.release();
                return unavailable(binding, requestId, intent, reason);
            }
            pending.add(admitted);
        }
        CompletableFuture<LanguageModelResult> backend;
        boolean closedMeanwhile;
        try {
            synchronized (this) {
                if (!pending.contains(admitted)) {
                    spend.release();
                    return admitted.result;
                }
                if (admitted.result.isCancelled()) {
                    pending.remove(admitted);
                    spend.release();
                    return admitted.result;
                }
                // Provider submission is contractually nonblocking. Serializing it with close
                // prevents starting new work after the service lifecycle has already ended.
                backend = Objects.requireNonNull(model.generate(grounded), "model future");
                admitted.backend = backend;
                closedMeanwhile = !pending.contains(admitted);
            }
        } catch (RuntimeException exception) {
            spend.release();
            complete(admitted, null, exception);
            return admitted.result;
        }
        if (closedMeanwhile) {
            backend.cancel(true);
        }
        backend.whenComplete((result, failure) -> {
            // The provider's own result carries the cost; a failed or cancelled future leaves it unknown.
            spend.settle(failure == null ? result : null);
            complete(admitted, result, failure);
        });
        return admitted.result;
    }

    /** Revalidates resident identity on main, then asynchronously commits caller-validated evidence. */
    public CompletableFuture<MemoryWriteResult> remember(
            Binding binding, ActorMemorySource source, String summary) {
        ApiResult<VillagerMindContext> resident = captureResident(binding);
        if (!resident.succeeded()) {
            if (resident.outcome() == ApiOutcome.NOT_FOUND
                    || resident.code().equals("stale_memory_binding")
                    || resident.code().equals("villagers_character_changed")) {
                return CompletableFuture.completedFuture(MemoryWriteResult.STALE_BINDING);
            }
            return memoryUnavailable();
        }
        synchronized (this) {
            return closed ? memoryUnavailable() : memory.remember(binding, source, summary);
        }
    }

    /**
     * Revalidates resident identity on main, then reads asynchronously what its character brings
     * to a talk with the ones in {@code with}: the newest of its durable history and what it
     * keeps of them ({@link DurableActorMemory#recall}).
     */
    public CompletableFuture<List<ActorMemoryEntry>> recall(Binding binding, int limit, Set<UUID> with) {
        if (!captureResident(binding).succeeded()) {
            return memoryUnavailable();
        }
        synchronized (this) {
            return closed ? memoryUnavailable() : memory.recall(binding, limit, with);
        }
    }

    /** Pure process-local token check; neither current Villagers identity nor body liveness is read. */
    public synchronized boolean isCurrent(Binding binding) {
        return !closed && memory.isCurrent(binding);
    }

    /**
     * Releases only this exact binding and drops the requests made under it: their callers get no
     * result, while a request the provider already has runs out and is charged what it cost.
     * Retained memory is preserved.
     */
    public boolean unbind(Binding binding) {
        List<PendingGeneration> dropped;
        synchronized (this) {
            if (!memory.unbind(binding)) {
                return false;
            }
            dropped = pending.stream().filter(generation -> generation.binding.equals(binding)).toList();
        }
        dropped.forEach(ActorMindService::drop);
        return true;
    }

    /** Cancels generation and starts nonblocking memory cleanup; durable rows are preserved. */
    @Override
    public void close() {
        closeAsync();
    }

    /**
     * Stops admission once and observes all cleanup without waiting on Paper's main thread.
     *
     * <p>Each caller receives a copy of the same termination outcome. Cancelling or completing
     * that copy cannot affect cleanup. Failures complete it exceptionally after memory cleanup;
     * later failures are suppressed on the first failure, preserving both provider and pool errors.
     */
    public CompletableFuture<Void> closeAsync() {
        List<PendingGeneration> cancelled;
        List<CompletableFuture<LanguageModelResult>> cancelledDetached;
        synchronized (this) {
            if (closed) {
                return termination.copy();
            }
            closed = true;
            cancelled = List.copyOf(pending);
            pending.clear();
            cancelledDetached = detached.takeForClose();
        }
        cancelledDetached.forEach(provider -> provider.cancel(true));
        Throwable cleanupFailure = null;
        for (PendingGeneration generation : cancelled) {
            try {
                cancel(generation);
            } catch (Throwable failure) {
                cleanupFailure = combineFailures(cleanupFailure, failure);
            }
        }
        try {
            model.close();
        } catch (Throwable failure) {
            cleanupFailure = combineFailures(cleanupFailure, failure);
        }
        final Throwable priorFailure = cleanupFailure;
        // Cancelled requests settled above; save their spend while the storage worker still admits work.
        CompletableFuture<Void> saved;
        try {
            saved = Objects.requireNonNull(budget.flush(), "spend flush future");
        } catch (Throwable failure) {
            saved = CompletableFuture.completedFuture(null);
        }
        saved.whenComplete((flushed, flushFailure) -> {
            try {
                Objects.requireNonNull(memory.closeAsync(), "memory cleanup future")
                        .whenComplete((ignored, failure) -> finishClose(combineFailures(priorFailure, failure)));
            } catch (Throwable failure) {
                finishClose(combineFailures(priorFailure, failure));
            }
        });
        return termination.copy();
    }

    private void finishClose(Throwable failure) {
        if (failure == null) {
            termination.complete(null);
        } else {
            termination.completeExceptionally(failure);
        }
    }

    private static Throwable combineFailures(Throwable first, Throwable next) {
        if (first == null) {
            return next;
        }
        if (next != null && next != first) {
            first.addSuppressed(next);
        }
        return first;
    }

    private ApiResult<VillagerMindContext> readResident(UUID actorId) {
        try {
            ApiResult<VillagerMindContext> result = Objects.requireNonNull(residentContexts.apply(actorId));
            if (result.succeeded() && !actorId.equals(result.value().orElseThrow().actorId())) {
                return ApiResult.failure(ApiOutcome.CONFLICT, "villagers_resident_actor_mismatch",
                        "Villagers returned another actor's resident context.");
            }
            if (result.outcome() != ApiOutcome.ACCEPTED) {
                return result;
            }
        } catch (RuntimeException | LinkageError failure) {
            // The provider boundary exposes only bounded availability, never exception text.
        }
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable",
                "Villagers could not provide current character context.");
    }

    /** Core's context for this actor, refused when Core answers for another actor. */
    ApiResult<ActorContext> readCore(UUID actorId) {
        ApiResult<ActorContext> result = contexts.capture(new ActorId(actorId));
        if (result.succeeded()
                && !actorId.equals(result.value().orElseThrow().actor().actorId().value())) {
            return ApiResult.failure(ApiOutcome.CONFLICT, "core_actor_identity_mismatch",
                    "Core returned another actor's context.");
        }
        return result;
    }

    private static <T> ApiResult<T> failureOf(ApiResult<?> result) {
        return ApiResult.failure(result.outcome(), result.code(), result.message());
    }

    /** The failed future of a memory operation refused here, the same for {@link DetachedMind}. */
    static <T> CompletableFuture<T> memoryUnavailable() {
        return CompletableFuture.failedFuture(new IllegalStateException(
                "Current Villagers character context is required for memory admission."));
    }

    private String admissionFailure(Binding binding, LanguageModelRequest request) {
        if (!isCurrent(binding)) {
            return "Actor memory binding is no longer current.";
        }
        // A pre-warm holds no dialogue place: the player's first line must never wait on one.
        if (request.intent() == LanguageModelRequest.Intent.DIALOGUE && pending.stream().anyMatch(generation ->
                generation.request.intent() == LanguageModelRequest.Intent.DIALOGUE && !generation.request.prewarm()
                        && generation.binding.actorId().equals(binding.actorId()) && !generation.result.isDone())) {
            return "This actor already has pending generation.";
        }
        return atCapacity() ? "Generation capacity is exhausted." : null;
    }

    /** Whether close has begun. Caller holds this service's monitor. */
    boolean closed() {
        return closed;
    }

    /**
     * Whether {@code maxPendingRequests} are out, bound and detached together, dropped ones whose
     * provider has not ended included. Caller holds this service's monitor.
     */
    boolean atCapacity() {
        return outstanding() >= maxPendingRequests;
    }

    /** Requests a provider still has, bound and detached together. Caller holds this service's monitor. */
    private int outstanding() {
        return pending.size() + detached.outstanding();
    }

    private void complete(PendingGeneration admitted, LanguageModelResult result, Throwable failure) {
        LanguageModelResult outcome;
        synchronized (this) {
            if (!pending.contains(admitted)) {
                return;
            }
            if (admitted.result.isDone()) {
                pending.remove(admitted); // Dropped while the provider worked: its result goes nowhere.
                return;
            }
            if (!isCurrent(admitted.binding)) {
                outcome = LanguageModelResult.unavailable(admitted.request, "Actor memory binding changed.");
            } else if (failure != null) {
                outcome = LanguageModelResult.unavailable(admitted.request, "Language-model generation failed.");
            } else if (result == null || !result.matches(admitted.request)) {
                outcome = LanguageModelResult.unavailable(admitted.request, "Language-model result identity is invalid.");
            } else {
                outcome = BusyDialogueFallback.apply(admitted.request, admitted.resident, result);
            }
        }
        // Keep lifecycle ownership until completion becomes visible. Concurrent close/rebind
        // can cancel this future here; completion then loses without publishing stale output.
        admitted.result.complete(outcome);
        synchronized (this) {
            pending.remove(admitted);
        }
    }

    /** Ends a request for its caller only; the provider future is left to run out and be charged. */
    private static void drop(PendingGeneration generation) {
        generation.result.cancel(true);
    }

    /** Shutdown only: also cuts the provider request short, at the cost of its reserved worst case. */
    private void cancel(PendingGeneration generation) {
        generation.result.cancel(true);
        CompletableFuture<LanguageModelResult> backend;
        synchronized (this) {
            backend = generation.backend;
        }
        if (backend != null) {
            backend.cancel(true);
        }
    }

    private static CompletableFuture<LanguageModelResult> unavailable(
            Binding binding, UUID requestId, LanguageModelRequest.Intent intent, String reason) {
        return CompletableFuture.completedFuture(new LanguageModelResult(binding.actorId(), requestId, intent,
                LanguageModelResult.Status.UNAVAILABLE, "", reason));
    }

    private static <T> ApiResult<T> threadRequired() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required",
                "Actor admission and context capture require the Paper server thread.");
    }

    private static <T> ApiResult<T> closedResult() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "actor_mind_closed", "Actor mind service is closed.");
    }

    private static <T> ApiResult<T> staleBinding() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "stale_memory_binding",
                "Actor memory binding is no longer current.");
    }

    /**
     * One admitted request: its identity, request-scoped resident evidence and futures. The backend
     * reference is guarded by the service monitor. A {@code result} that is done while the entry is
     * still pending is a dropped request waiting for its provider future to end.
     */
    private static final class PendingGeneration {
        private final Binding binding;
        private final LanguageModelRequest request;
        private final VillagerMindContext resident;
        private final CompletableFuture<LanguageModelResult> result = new CompletableFuture<>();
        private CompletableFuture<LanguageModelResult> backend;

        private PendingGeneration(
                Binding binding, LanguageModelRequest request, VillagerMindContext resident) {
            this.binding = binding;
            this.request = request;
            this.resident = resident;
        }
    }
}
