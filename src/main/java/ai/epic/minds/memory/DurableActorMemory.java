package ai.epic.minds.memory;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns bounded asynchronous PostgreSQL memory operations and process-local character bindings.
 *
 * <p>The supplied {@link CharacterMemoryRepository} is already initialized; construction and
 * binding perform no JDBC work. One worker executes reads and writes, with a total admitted
 * operation bound and no caller-thread fallback. The repository is the sole memory authority:
 * there is no volatile success path or empty-read fallback when storage fails.
 *
 * <p>Queued operations recheck their opaque binding before starting. Once a write begins, its
 * immutable character identity and source belong to that original character even if a Core
 * actor slot is rebound before commit. Successful completion acknowledges that durable write;
 * it does not publish anything into the replacement binding. A late read is rejected if its
 * binding changed. Cancellation skips queued work but does not promise rollback of running SQL;
 * a failed commit acknowledgement can have an unknown durable outcome. Reconcile such writes
 * by their original character/source key rather than inventing a new source identifier.
 *
 * <p>{@link #rememberObserved} writes a caller-attributed observation without a binding token,
 * so event ingestion never replaces or cancels a live dialogue binding; its caller owns the
 * character attribution. The optional {@link IngestionCursorStore} runs on the same worker, so a
 * cursor saved after a batch's write futures completed is never ahead of those writes.
 * {@link #runOnStorage} lends that worker to another owner's blocking SQL on the shared pool (the
 * spend store), under the same operation bound, so the pool keeps one writer. {@link #state} says
 * how busy the worker is and how its latest database work ended, without asking the database.
 *
 * <p>{@link #close()} stops admission immediately, rejects queued work and invalidates leases.
 * A running operation finishes under the repository's configured JDBC deadlines, then the same
 * worker closes the repository/pool. The worker is non-daemon to allow bounded cleanup during
 * process shutdown. {@link #closeAsync()} exposes cleanup completion without blocking Paper's
 * main thread. No method accesses Core, logs prompts, starts a model, or deletes character rows.
 *
 * <p>Operation futures normally complete on the storage worker; immediate rejections and queued
 * cancellation may complete on the caller's thread. Completion handlers must not block awaiting
 * another memory operation or {@link #closeAsync()}, because cleanup and SQL share that worker.
 * Chain dependent work with {@code thenCompose}, or use an asynchronous callback on a consumer-owned
 * executor. JDBC deadlines do not bound time a consumer spends inside a completion handler.
 */
public final class DurableActorMemory implements AutoCloseable {
    private final CharacterMemoryRepository repository;
    private final IngestionCursorStore cursors;
    private final ActorMemoryBindings bindings;
    private final int retainedEntries;
    private final int maxPendingOperations;
    private final Clock clock;
    private final MeetingCoverage meetingCoverage;
    private final ThreadPoolExecutor executor;
    private final CompletableFuture<Void> termination = new CompletableFuture<>();
    private int pendingOperations;
    private MemoryStorageState.Failure lastFailure;
    private Instant lastSuccessAt;
    private boolean closed;

    public DurableActorMemory(
            CharacterMemoryRepository repository,
            int maxActors,
            int retainedEntries,
            int maxPendingOperations,
            Clock clock
    ) {
        this(repository, null, maxActors, retainedEntries, maxPendingOperations, clock);
    }

    /** Adds an initialized cursor store; a null store makes cursor operations fail. */
    public DurableActorMemory(
            CharacterMemoryRepository repository,
            IngestionCursorStore cursors,
            int maxActors,
            int retainedEntries,
            int maxPendingOperations,
            Clock clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.cursors = cursors;
        this.bindings = new ActorMemoryBindings(maxActors);
        if (retainedEntries < 1 || retainedEntries > 128 || maxPendingOperations < 1) {
            throw new IllegalArgumentException("Memory retention must be 1..128 and operation capacity positive.");
        }
        this.retainedEntries = retainedEntries;
        this.maxPendingOperations = maxPendingOperations;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.meetingCoverage = new MeetingCoverage(maxActors, clock);
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(maxPendingOperations), runnable -> {
                    Thread thread = new Thread(runnable, "EpicAI-Minds-Character-Memory");
                    thread.setDaemon(false);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    public synchronized Binding bind(UUID actorId, UUID memoryIdentity) {
        requireOpen();
        return bindings.bind(actorId, memoryIdentity);
    }

    public synchronized boolean unbind(Binding binding) {
        return bindings.unbind(binding);
    }

    public synchronized boolean isCurrent(Binding binding) {
        return !closed && bindings.isCurrent(binding);
    }

    /** Counts only current process-local actor associations, never durable character rows. */
    public synchronized int actorCount() {
        return bindings.actorCount();
    }

    /** Acknowledges accepted memory only after the repository transaction succeeds. */
    public CompletableFuture<MemoryWriteResult> remember(
            Binding binding, ActorMemorySource source, String summary) {
        Objects.requireNonNull(binding, "binding");
        synchronized (this) {
            if (closed) {
                return CompletableFuture.failedFuture(closedFailure());
            }
            if (!bindings.isCurrent(binding)) {
                return CompletableFuture.completedFuture(MemoryWriteResult.STALE_BINDING);
            }
        }
        // Validate bounded immutable data before enqueue, without retaining raw dialogue.
        ActorMemoryEntry entry = new ActorMemoryEntry(
                binding.actorId(), binding.memoryIdentity(), source, summary, clock.instant());
        return submit(binding, () -> repository.remember(entry, retainedEntries),
                () -> MemoryWriteResult.STALE_BINDING);
    }

    /**
     * Commits an observation the caller has already attributed to {@code memoryIdentity}.
     * No binding is read or replaced; the same receipt rules make replays duplicates.
     */
    public CompletableFuture<MemoryWriteResult> rememberObserved(
            UUID actorId, UUID memoryIdentity, ActorMemorySource source, String summary) {
        return rememberObserved(actorId, memoryIdentity, source, summary, Optional.empty(), Optional.empty());
    }

    /**
     * As {@link #rememberObserved(UUID, UUID, ActorMemorySource, String)}, for an observation that
     * is about a player: it is stored with that player and its topic, and is never a confidence.
     *
     * @param aboutPlayer the player the line is about, when it is about one
     * @param topic the line's subject as one lowercase word, when it is about a player
     */
    public CompletableFuture<MemoryWriteResult> rememberObserved(
            UUID actorId, UUID memoryIdentity, ActorMemorySource source, String summary, Optional<UUID> aboutPlayer,
            Optional<String> topic) {
        ActorMemoryEntry entry = new ActorMemoryEntry(actorId, memoryIdentity, source, summary, clock.instant(),
                Objects.requireNonNull(aboutPlayer, "aboutPlayer"), Objects.requireNonNull(topic, "topic"), false, java.util.Optional.empty());
        return submit(null, () -> repository.remember(entry, retainedEntries), null);
    }

    /** Exact retained name recognition, off the server thread and under the ordinary storage bound. */
    public CompletableFuture<Optional<Set<UUID>>> knownPlayerEvidence(UUID memoryIdentity) {
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        return submit(null, () -> repository.knownPlayerEvidence(memoryIdentity), null);
    }

    /**
     * Actual published contacts, including unnamed/false-name players. Any failed acknowledgement
     * invalidates this incarnation's absence certificate for this run; positive receipts remain useful.
     */
    public CompletableFuture<MemoryWriteResult> rememberMeeting(PlayerMeeting meeting) {
        Objects.requireNonNull(meeting, "meeting");
        var saved = submit(null, () -> repository.rememberMeeting(meeting), null);
        saved.whenComplete((result, failure) -> {
            meetingCoverage.resolved(meeting.characterId(), meeting.publicationId(), failure == null
                    && (result == MemoryWriteResult.ACCEPTED || result == MemoryWriteResult.DUPLICATE));
        });
        return saved;
    }

    /**
     * Complete publication-contact coverage only for an incarnation recorded after this running
     * collector began, never for legacy history or a run with an unacknowledged contact.
     * The behavior owner must also cover its own non-dialogue encounters before inferring stranger.
     */
    public CompletableFuture<Optional<Set<UUID>>> knownPlayers(UUID memoryIdentity, Instant characterCreatedAt) {
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        Objects.requireNonNull(characterCreatedAt, "characterCreatedAt");
        return submit(null, () -> meetingCoverage.complete(memoryIdentity, characterCreatedAt)
                ? repository.knownPlayerEvidence(memoryIdentity) : Optional.empty(), null);
    }

    /** Blocks absence while an admitted player line awaits actual reply publication and SQL acknowledgement. */
    public void beginMeeting(UUID characterId, UUID publicationId) {
        meetingCoverage.begin(Objects.requireNonNull(characterId, "characterId"),
                Objects.requireNonNull(publicationId, "publicationId"));
    }

    /** A published contact deliberately not retained, or an unknown acknowledgement, defeats absence. */
    public void incompleteMeetings(UUID characterId) {
        meetingCoverage.incomplete(Objects.requireNonNull(characterId, "characterId"));
    }

    /** Commits itemized facts already attributed by the completed-exchange ingestion owner. */
    public CompletableFuture<MemoryWriteResult> rememberDeal(PlayerDealRecord deal) {
        Objects.requireNonNull(deal, "deal");
        return submit(null, () -> repository.rememberDeal(deal, retainedEntries), null);
    }

    /**
     * Admits one memory of a conversation that has ended, for the character its caller attributed.
     * Like {@link #rememberObserved} it needs no binding, since the conversation's binding is gone
     * by the time its summary exists, and it replaces or cancels none.
     *
     * @param counterpart the player, or the other resident's character, the conversation was with
     * @param topic the memory's subject as one lowercase word
     * @param confidential whether it was told in confidence
     */
    public CompletableFuture<MemoryWriteResult> rememberConversation(
            UUID actorId, UUID memoryIdentity, ActorMemorySource source, String summary, UUID counterpart,
            String topic, boolean confidential, java.util.Optional<java.util.Set<UUID>> foldedSources) {
        ActorMemoryEntry entry = new ActorMemoryEntry(actorId, memoryIdentity, source, summary, clock.instant(),
                Optional.of(Objects.requireNonNull(counterpart, "counterpart")),
                Optional.of(Objects.requireNonNull(topic, "topic")), confidential, foldedSources);
        return submit(null, () -> repository.remember(entry, retainedEntries), null);
    }

    /** Loads one consumer's cursor on the storage worker. */
    public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId) {
        IngestionCursorStore store = requireCursors();
        return submit(null, () -> store.load(consumerId), null);
    }

    /** Commits the reported gap reasons and page position on the same storage worker as the receipt writes. */
    public CompletableFuture<Void> saveCursorWithGaps(String consumerId, IngestionCursor cursor, Set<IngestionCursorStore.Gap> gaps) {
        IngestionCursorStore store = requireCursors();
        var snapshot = Set.copyOf(gaps);
        return submit(null, () -> { store.saveWithGaps(consumerId, cursor, snapshot); return null; }, null);
    }

    /** Saves one consumer's cursor on the storage worker, after every write admitted before it. */
    public CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor) {
        IngestionCursorStore store = requireCursors();
        return submit(null, () -> {
            store.save(consumerId, cursor);
            return null;
        }, null);
    }

    /**
     * Runs another owner's blocking storage work on this worker, after everything admitted before it.
     * The work must use only the shared pool and must not wait on a memory future. It counts against
     * the operation bound and fails like any other operation when that is exhausted or this owner closed.
     */
    public <T> CompletableFuture<T> runOnStorage(Callable<T> work) {
        return submit(null, Objects.requireNonNull(work, "work"), null);
    }

    /** How busy the storage worker is and how its latest work ended, from this process's own records. Any thread. */
    public synchronized MemoryStorageState state() {
        return new MemoryStorageState(pendingOperations, maxPendingOperations, closed, Optional.ofNullable(lastFailure),
                Optional.ofNullable(lastSuccessAt));
    }

    /** Notes a failure only when the database raised it: a stale binding or a refused value says nothing of storage. */
    private synchronized void noteFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null && cause.getCause() != cause; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                lastFailure = new MemoryStorageState.Failure(sql.getClass().getSimpleName() + ", SQLSTATE "
                        + (sql.getSQLState() == null ? "none" : sql.getSQLState()), clock.instant());
                return;
            }
        }
    }

    private synchronized void noteSuccess() {
        lastSuccessAt = clock.instant();
    }

    private IngestionCursorStore requireCursors() {
        if (cursors == null) {
            throw new IllegalStateException("No ingestion cursor store is configured.");
        }
        return cursors;
    }

    /**
     * Reads what one character brings to a talk with the ones in {@code with}: the newest
     * {@code limit} of each kind the repository keeps apart, what it keeps of those ones and what
     * it knows people as ({@link CharacterMemoryRepository#recall}). The limit is held to what is
     * retained; storage failure is never an empty history.
     *
     * @param with the ones the talk is with, at most {@link CharacterMemoryRepository#MAX_WITH}
     */
    public CompletableFuture<List<ActorMemoryEntry>> recall(Binding binding, int limit, Set<UUID> with) {
        Objects.requireNonNull(binding, "binding");
        Set<UUID> asked = asked(limit, with);
        int boundedLimit = Math.min(limit, retainedEntries);
        return submit(binding, () -> {
            List<ActorMemoryEntry> entries = recalled(binding.memoryIdentity(), boundedLimit, asked);
            if (!isCurrent(binding)) {
                throw staleFailure();
            }
            return entries;
        }, () -> { throw staleFailure(); });
    }

    /**
     * As {@link #recall}, without a binding, for a caller that has attributed the character itself
     * and holds no conversation with it, such as a talk between two residents. Nothing is bound,
     * replaced or cancelled.
     */
    public CompletableFuture<List<ActorMemoryEntry>> recallCharacter(UUID memoryIdentity, int limit, Set<UUID> with) {
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        Set<UUID> asked = asked(limit, with);
        int boundedLimit = Math.min(limit, retainedEntries);
        return submit(null, () -> recalled(memoryIdentity, boundedLimit, asked), null);
    }

    private static Set<UUID> asked(int limit, Set<UUID> with) {
        if (limit < 0) {
            throw new IllegalArgumentException("Recall limit must not be negative.");
        }
        Set<UUID> asked = Set.copyOf(Objects.requireNonNull(with, "with"));
        if (asked.size() > CharacterMemoryRepository.MAX_WITH) {
            throw new IllegalArgumentException("A recall asks after at most " + CharacterMemoryRepository.MAX_WITH
                    + " counterparts.");
        }
        return asked;
    }

    /** One blocking read on the storage worker, refused when storage answers outside its own contract. */
    private List<ActorMemoryEntry> recalled(UUID memoryIdentity, int limit, Set<UUID> asked) throws Exception {
        List<ActorMemoryEntry> entries = List.copyOf(repository.recall(memoryIdentity, limit, asked));
        if (entries.size() > CharacterMemoryRepository.most(limit, asked.size()) || entries.stream()
                .anyMatch(entry -> !memoryIdentity.equals(entry.memoryIdentity()))) {
            throw new IllegalStateException("Stored memory returned an invalid character scope or bound.");
        }
        return entries;
    }

    /** Stops new operations without waiting for active JDBC or pool cleanup on the caller thread. */
    @Override
    public void close() {
        closeAsync();
    }

    /** Returns the same future for every close; exceptional completion reports cleanup failure. */
    public CompletableFuture<Void> closeAsync() {
        List<Runnable> queued = new ArrayList<>();
        synchronized (this) {
            if (closed) {
                return termination;
            }
            closed = true;
            bindings.close();
            executor.getQueue().drainTo(queued);
        }
        // Schedule cleanup before notifying callers: a caller's completion callback may wait
        // for cleanup, which must not depend on that callback returning to this close method.
        executor.execute(() -> {
            try {
                repository.close();
                termination.complete(null);
            } catch (Exception failure) {
                termination.completeExceptionally(failure);
            }
        });
        executor.shutdown();
        for (Runnable task : queued) {
            ((MemoryOperation<?>) task).reject(closedFailure());
        }
        return termination;
    }

    private <T> CompletableFuture<T> submit(Binding binding, Callable<T> work, Callable<T> stale) {
        MemoryOperation<T> operation = new MemoryOperation<>(binding, work, stale);
        synchronized (this) {
            if (closed) {
                return CompletableFuture.failedFuture(closedFailure());
            }
            if (pendingOperations >= maxPendingOperations) {
                return CompletableFuture.failedFuture(new RejectedExecutionException("Actor memory operation capacity is exhausted."));
            }
            pendingOperations++;
            try {
                executor.execute(operation);
            } catch (RejectedExecutionException failure) {
                operation.release();
                return CompletableFuture.failedFuture(failure);
            }
        }
        operation.result.whenComplete((ignored, failure) -> {
            if (operation.result.isCancelled() && executor.remove(operation)) {
                operation.release();
            }
        });
        return operation.result;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Durable actor memory is closed.");
        }
    }

    private static RejectedExecutionException closedFailure() {
        return new RejectedExecutionException("Durable actor memory is closed.");
    }

    private static IllegalStateException staleFailure() {
        return new IllegalStateException("Actor memory binding is no longer current.");
    }

    /**
     * Owns one immutable request and its capacity permit until SQL terminates or queue removal.
     * A null binding marks binding-free work (observations and cursors) that is always current.
     */
    private final class MemoryOperation<T> implements Runnable {
        private final Binding binding;
        private final Callable<T> work;
        private final Callable<T> stale;
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private final AtomicBoolean released = new AtomicBoolean();

        private MemoryOperation(Binding binding, Callable<T> work, Callable<T> stale) {
            this.binding = binding;
            this.work = work;
            this.stale = stale;
        }

        @Override
        public void run() {
            try {
                boolean current;
                synchronized (DurableActorMemory.this) {
                    if (result.isCancelled()) {
                        return;
                    }
                    if (closed) {
                        throw closedFailure();
                    }
                    current = binding == null || bindings.isCurrent(binding);
                }
                T value = current ? work.call() : stale.call();
                if (current) {
                    noteSuccess();
                }
                release();
                result.complete(value);
            } catch (Exception failure) {
                noteFailure(failure);
                release();
                result.completeExceptionally(failure);
            } finally {
                release();
            }
        }

        private void reject(RuntimeException failure) {
            release();
            result.completeExceptionally(failure);
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                synchronized (DurableActorMemory.this) {
                    pendingOperations--;
                }
            }
        }
    }
}
