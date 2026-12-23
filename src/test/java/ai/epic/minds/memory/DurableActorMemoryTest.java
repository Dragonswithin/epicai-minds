package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Offline persistence-lifecycle tests with a shared fake durable store and latch-controlled I/O.
 * Proves restart/identity behavior, bounded admission, stale work, the reported state and cleanup without opening
 * PostgreSQL, starting Paper, or invoking any model. JDBC SQL is verified in repository tests.
 */
final class DurableActorMemoryTest {
    @Test
    void failedMeetingAcknowledgementDefeatsAbsenceEvenAfterStorageRecovers() {
        Repository repository = new Repository(new Storage());
        Instant now = Instant.parse("2026-11-17T08:00:00Z");
        DurableActorMemory memory = new DurableActorMemory(repository, 8, 4, 4,
                Clock.fixed(now, java.time.ZoneOffset.UTC));
        UUID character = UUID.randomUUID();
        try {
            assertEquals(Optional.of(Set.of()), memory.knownPlayers(character, now).join());
            repository.failure = new SQLException("unknown commit acknowledgement");
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> memory.rememberMeeting(new PlayerMeeting(UUID.randomUUID(), UUID.randomUUID(), character,
                            UUID.randomUUID(), now)).join());
            repository.failure = null;
            assertEquals(Optional.empty(), memory.knownPlayers(character, now).join());
            assertEquals(Optional.empty(), memory.knownPlayers(UUID.randomUUID(), now.minusNanos(1)).join());
        } finally {
            memory.closeAsync().join();
        }
    }

    @Test
    void constructionAndBindingPerformNoIoAndRepositoryRunsOffCallerThread() throws Exception {
        Repository repository = new Repository(new Storage());
        DurableActorMemory memory = memory(repository, 2);
        try {
            var binding = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            assertEquals(0, repository.calls.get());
            assertEquals(MemoryWriteResult.ACCEPTED, memory.remember(binding, source(), "Observed rain.").get());
            assertNotEquals(Thread.currentThread().getName(), repository.workerThread);
            assertEquals("Observed rain.", memory.recall(binding, 4, Set.of()).get().getFirst().summary());
        } finally {
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void restartAndDifferentCoreActorRecoverSameCharacterWithoutDeletingPredecessor() throws Exception {
        Storage storage = new Storage();
        UUID character = UUID.randomUUID();
        UUID firstActor = UUID.randomUUID();
        DurableActorMemory first = memory(new Repository(storage), 2);
        var firstBinding = first.bind(firstActor, character);
        first.remember(firstBinding, source(), "Met the baker.").get();
        first.closeAsync().get(5, TimeUnit.SECONDS);

        DurableActorMemory restarted = memory(new Repository(storage), 2);
        try {
            var recovered = restarted.bind(UUID.randomUUID(), character);
            ActorMemoryEntry entry = restarted.recall(recovered, 4, Set.of()).get().getFirst();
            assertEquals("Met the baker.", entry.summary());
            assertEquals(firstActor, entry.actorId());
            var replacement = restarted.bind(recovered.actorId(), UUID.randomUUID());
            assertTrue(restarted.recall(replacement, 4, Set.of()).get().isEmpty());
            var restored = restarted.bind(recovered.actorId(), character);
            assertEquals(1, restarted.recall(restored, 4, Set.of()).get().size());
            assertEquals(MemoryWriteResult.STALE_BINDING,
                    restarted.remember(firstBinding, source(), "Stale.").get());
        } finally {
            restarted.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void observedWriteNeedsNoBindingAndLeavesTheLiveBindingCurrent() throws Exception {
        Storage storage = new Storage();
        UUID character = UUID.randomUUID();
        DurableActorMemory memory = memory(new Repository(storage), 4);
        try {
            var binding = memory.bind(UUID.randomUUID(), character);
            assertEquals(MemoryWriteResult.ACCEPTED,
                    memory.rememberObserved(UUID.randomUUID(), character, source(), "Sam attacked me.").get());
            assertTrue(memory.isCurrent(binding));
            assertEquals("Sam attacked me.", memory.recall(binding, 4, Set.of()).get().getFirst().summary());
            assertTrue(memory.recall(binding, 4, Set.of()).get().getFirst().counterpart().isEmpty());
            UUID sam = UUID.randomUUID();
            assertEquals(MemoryWriteResult.ACCEPTED, memory.rememberObserved(UUID.randomUUID(), character, source(),
                    "Sam attacked me again.", Optional.of(sam), Optional.of("danger")).get());
            ActorMemoryEntry named = memory.recall(binding, 4, Set.of()).get().getFirst();
            assertEquals(Optional.of(sam), named.counterpart(), "an event that names a player is stored with that player");
            assertEquals(Optional.of("danger"), named.topic());
            assertFalse(named.confidential());
            assertEquals(memory.recall(binding, 4, Set.of()).get(), memory.recallCharacter(character, 4, Set.of()).get(),
                    "a character's memories can be read with no binding");
            assertEquals(1, memory.recallCharacter(character, 1, Set.of()).get().size());
            memory.recall(binding, 4, Set.of(sam)).get();
            assertEquals(Set.of(sam), storage.askedAfter, "whom a talk is with is handed on to storage");
            Set<UUID> tooMany = java.util.stream.Stream.generate(UUID::randomUUID)
                    .limit(CharacterMemoryRepository.MAX_WITH + 1).collect(java.util.stream.Collectors.toSet());
            assertThrows(IllegalArgumentException.class, () -> memory.recallCharacter(character, 4, tooMany));
            assertThrows(NullPointerException.class, () -> memory.recall(binding, 4, null));
            assertTrue(memory.recallCharacter(UUID.randomUUID(), 4, Set.of()).get().isEmpty());
            assertTrue(memory.isCurrent(binding), "and reading them so takes or replaces none");
            assertThrows(IllegalStateException.class, () -> memory.loadCursor("core-events"));
        } finally {
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void runningAndQueuedOperationsShareOneBoundWithoutCallerRuns() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        try {
            var binding = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var active = memory.remember(binding, source(), "First.");
            await(repository.entered);
            var queued = memory.recall(binding, 4, Set.of());

            CompletionException failure = assertThrows(CompletionException.class,
                    () -> memory.remember(binding, source(), "Excess.").join());
            assertInstanceOf(RejectedExecutionException.class, failure.getCause());
            assertEquals(1, repository.calls.get());
            assertFalse(queued.isDone());
            repository.proceed.countDown();
            assertEquals(MemoryWriteResult.ACCEPTED, active.get());
            assertEquals(1, queued.get().size());
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void queuedStaleWriteDoesNotReachRepository() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        try {
            var blocker = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var old = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var active = memory.remember(blocker, source(), "Active.");
            await(repository.entered);
            var stale = memory.remember(old, source(), "Must not commit.");
            memory.bind(old.actorId(), UUID.randomUUID());
            repository.proceed.countDown();

            active.get();
            assertEquals(MemoryWriteResult.STALE_BINDING, stale.get());
            assertEquals(1, repository.calls.get());
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void startedWriteCommitsOnlyOriginalCharacterAfterActorSlotRebind() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        try {
            var old = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var active = memory.remember(old, source(), "Original character observation.");
            await(repository.entered);
            var replacement = memory.bind(old.actorId(), UUID.randomUUID());
            repository.proceed.countDown();

            assertEquals(MemoryWriteResult.ACCEPTED, active.get());
            assertTrue(memory.recall(replacement, 4, Set.of()).get().isEmpty());
            var original = memory.bind(UUID.randomUUID(), old.memoryIdentity());
            assertEquals("Original character observation.", memory.recall(original, 4, Set.of()).get().getFirst().summary());
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void lateReadRejectsInvalidatedBindingInsteadOfPublishingOldCharacterHistory() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        try {
            var old = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var read = memory.recall(old, 4, Set.of());
            await(repository.entered);
            memory.bind(old.actorId(), UUID.randomUUID());
            repository.proceed.countDown();

            assertInstanceOf(IllegalStateException.class,
                    assertThrows(CompletionException.class, read::join).getCause());
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void sqlFailuresRemainExceptionalWithoutVolatileAcceptanceOrEmptyReadFallback() throws Exception {
        Repository repository = new Repository(new Storage());
        repository.failure = new SQLException("Simulated storage failure");
        DurableActorMemory memory = memory(repository, 2);
        try {
            var binding = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            assertInstanceOf(SQLException.class, assertThrows(CompletionException.class,
                    () -> memory.remember(binding, source(), "Unsaved.").join()).getCause());
            assertInstanceOf(SQLException.class, assertThrows(CompletionException.class,
                    () -> memory.recall(binding, 4, Set.of()).join()).getCause());
            assertTrue(repository.storage.rows.isEmpty());
        } finally {
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void closeRejectsQueuedWorkThenDrainsActiveTransactionAndClosesRepositoryOnce() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        var binding = memory.bind(UUID.randomUUID(), UUID.randomUUID());
        var active = memory.remember(binding, source(), "Already started.");
        await(repository.entered);
        var queued = memory.remember(binding, source(), "Never started.");
        try {
            CompletableFuture<Void> closed = memory.closeAsync();
            assertFalse(closed.isDone());
            assertInstanceOf(RejectedExecutionException.class,
                    assertThrows(CompletionException.class, queued::join).getCause());
            assertEquals(0, repository.closes.get());
            assertFalse(memory.isCurrent(binding));
            repository.proceed.countDown();

            assertEquals(MemoryWriteResult.ACCEPTED, active.get());
            closed.get(5, TimeUnit.SECONDS);
            memory.closeAsync().get(5, TimeUnit.SECONDS);
            assertEquals(1, repository.closes.get());
            assertEquals(1, repository.calls.get());
            assertNotEquals(Thread.currentThread().getName(), repository.closeThread);
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void cancellationSkipsQueuedSqlButRunningSqlKeepsCapacityUntilItReturns() throws Exception {
        Repository repository = blockedRepository();
        DurableActorMemory memory = memory(repository, 2);
        try {
            var binding = memory.bind(UUID.randomUUID(), UUID.randomUUID());
            var active = memory.remember(binding, source(), "Running.");
            await(repository.entered);
            var queued = memory.remember(binding, source(), "Cancelled queue.");
            assertTrue(queued.cancel(true));
            var replacement = memory.recall(binding, 4, Set.of());
            assertTrue(active.cancel(true));
            assertInstanceOf(RejectedExecutionException.class, assertThrows(CompletionException.class,
                    () -> memory.recall(binding, 4, Set.of()).join()).getCause());
            repository.proceed.countDown();

            assertEquals(1, replacement.get().size());
            assertEquals(2, repository.calls.get());
        } finally {
            repository.proceed.countDown();
            memory.closeAsync().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void itsStateCountsTheWorkAndTellsADatabaseFailureFromEverythingElse() throws Exception {
        Repository repository = blockedRepository();
        Instant now = Instant.parse("2026-11-17T08:00:00Z");
        DurableActorMemory memory = new DurableActorMemory(repository, 8, 4, 1, Clock.fixed(now, java.time.ZoneOffset.UTC));
        assertEquals(new MemoryStorageState(0, 1, false, Optional.empty(), Optional.empty()), memory.state());
        assertEquals(0, repository.calls.get(), "reading the state asks nothing of the database");
        CompletableFuture<List<ActorMemoryEntry>> running = memory.recallCharacter(UUID.randomUUID(), 4, Set.of());
        await(repository.entered);
        assertEquals(1, memory.state().pending());
        assertInstanceOf(RejectedExecutionException.class,
                assertThrows(ExecutionException.class, () -> memory.runOnStorage(() -> 1).get()).getCause());
        repository.proceed.countDown();
        running.get(5, TimeUnit.SECONDS);
        assertThrows(ExecutionException.class, () -> memory.runOnStorage(() -> {
            throw new IllegalArgumentException("A page holds 1..100 entries.");
        }).get(5, TimeUnit.SECONDS));
        assertEquals(new MemoryStorageState(0, 1, false, Optional.empty(), Optional.of(now)), memory.state(),
                "neither work turned away nor a refused value is a failure of the database");

        repository.failure = new SQLException("Connection to 192.0.2.7:5432 refused", "08001");
        assertThrows(ExecutionException.class,
                () -> memory.recallCharacter(UUID.randomUUID(), 4, Set.of()).get(5, TimeUnit.SECONDS));
        assertEquals(Optional.of(new MemoryStorageState.Failure("SQLException, SQLSTATE 08001", now)), memory.state().lastFailure());
        assertTrue(memory.state().failing());
        assertFalse(memory.state().toString().contains("192.0.2.7"));
        memory.closeAsync().get(5, TimeUnit.SECONDS);
        assertTrue(memory.state().closed());
    }

    private static DurableActorMemory memory(Repository repository, int capacity) {
        return new DurableActorMemory(repository, 8, 4, capacity, Clock.systemUTC());
    }

    private static ActorMemorySource source() {
        return new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, Instant.EPOCH);
    }

    private static Repository blockedRepository() {
        Repository repository = new Repository(new Storage());
        repository.entered = new CountDownLatch(1);
        repository.proceed = new CountDownLatch(1);
        return repository;
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS), "Fake repository did not reach the controlled I/O boundary.");
    }

    /** Shared fake durable rows survive repository/owner replacement; not a production fallback. */
    private static final class Storage {
        private final Map<UUID, LinkedHashMap<UUID, ActorMemoryEntry>> rows = new HashMap<>();
        /** Whom the newest recall asked after. */
        private volatile Set<UUID> askedAfter = Set.of();
    }

    /** Fake JDBC boundary with controllable delay/failure; close never discards durable rows. */
    private static final class Repository implements CharacterMemoryRepository {
        private final Storage storage;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();
        private volatile CountDownLatch entered;
        private volatile CountDownLatch proceed;
        private volatile SQLException failure;
        private volatile String workerThread;
        private volatile String closeThread;

        private Repository(Storage storage) {
            this.storage = storage;
        }

        @Override
        public void initializeSchema() {
            throw new AssertionError("Owner construction must not initialize SQL.");
        }

        @Override
        public MemoryWriteResult remember(ActorMemoryEntry entry, int retain) throws SQLException {
            beforeIo();
            synchronized (storage) {
                var entries = storage.rows.computeIfAbsent(entry.memoryIdentity(), ignored -> new LinkedHashMap<>());
                ActorMemoryEntry prior = entries.get(entry.source().sourceId());
                if (prior != null) {
                    return prior.source().equals(entry.source()) && prior.summary().equals(entry.summary())
                            ? MemoryWriteResult.DUPLICATE : MemoryWriteResult.SOURCE_CONFLICT;
                }
                entries.put(entry.source().sourceId(), entry);
                if (entries.size() > retain) {
                    entries.pollFirstEntry();
                }
                return MemoryWriteResult.ACCEPTED;
            }
        }

        @Override
        public Optional<Set<UUID>> knownPlayerEvidence(UUID identity) throws SQLException {
            beforeIo();
            return Optional.of(Set.of());
        }

        @Override
        public MemoryWriteResult rememberMeeting(PlayerMeeting meeting) throws SQLException {
            beforeIo();
            return MemoryWriteResult.ACCEPTED;
        }

        @Override
        public MemoryWriteResult rememberDeal(PlayerDealRecord deal, int retain) throws SQLException {
            return remember(deal.asMemory(), retain);
        }

        @Override
        public List<ActorMemoryEntry> recall(UUID memoryIdentity, int limit, Set<UUID> with) throws SQLException {
            beforeIo();
            synchronized (storage) {
                storage.askedAfter = with;
                var entries = storage.rows.get(memoryIdentity);
                return entries == null ? List.of() : entries.reversed().values().stream().limit(limit).toList();
            }
        }

        @Override
        public void close() {
            closes.incrementAndGet();
            closeThread = Thread.currentThread().getName();
        }

        private void beforeIo() throws SQLException {
            calls.incrementAndGet();
            workerThread = Thread.currentThread().getName();
            if (entered != null) {
                entered.countDown();
            }
            if (proceed != null) {
                try {
                    if (!proceed.await(5, TimeUnit.SECONDS)) {
                        throw new SQLException("Fake I/O gate timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("Fake I/O interrupted", interrupted);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
