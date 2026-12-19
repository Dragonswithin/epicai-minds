package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import ai.epic.minds.memory.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real inbox SQL plus controlled write acknowledgements; no server, provider, current roster or invented facts. */
final class VillageHistoryReplayTest {
    private final UUID source = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final ArrayDeque<Runnable> main = new ArrayDeque<>();
    private final Memory memory = new Memory();
    private final List<String> logs = new ArrayList<>();
    private final List<VillageHistoryEvent> events = new ArrayList<>();
    private JdbcVillageHistoryStore history;
    private DurableActorMemory worker;
    private VillageHistoryReplay replay;
    private Optional<VillageReplayPort> current;
    private Set<VillageReplayPort.Gap> gaps = Set.of();
    private boolean validWorld = true;
    private int deferAt;
    private int workCalls;
    private Callable<?> delayed;
    private CompletableFuture<Object> delayedReply;

    @BeforeEach void setup() throws Exception {
        JdbcDataSource data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(data, () -> { }).initializeSchema();
        history = new JdbcVillageHistoryStore(data);
        worker = mock(DurableActorMemory.class);
        when(worker.runOnStorage(any())).thenAnswer(call -> {
            Callable<?> work = call.getArgument(0);
            if (++workCalls == deferAt) { delayed = work; delayedReply = new CompletableFuture<>(); return delayedReply; }
            try { return CompletableFuture.completedFuture(work.call()); }
            catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
        });
        current = Optional.of((after, limit) -> {
            long position = after.map(IngestionCursor::sequence).orElse(0L);
            var selected = events.stream().filter(e -> e.sequence() > position).limit(limit).toList();
            long next = selected.isEmpty() ? position : selected.getLast().sequence();
            return Optional.of(new VillageReplayPort.Page(source, selected, new IngestionCursor(source, next),
                    1, events.isEmpty() ? 0 : events.getLast().sequence(), gaps));
        });
        replay = owner();
    }

    private VillageHistoryReplay owner() {
        return new VillageHistoryReplay(() -> current, history, worker, memory, main::add, () -> true,
                id -> validWorld && id.equals(world), logs::add);
    }
    private void poll() { replay.poll(); drain(); }
    private void drain() { while (!main.isEmpty()) main.remove().run(); }
    private void release() throws Exception { delayedReply.complete(delayed.call()); drain(); }

    @Test void archiveCommitAndEachRecipientMustPrecedeSourceAcknowledgement() throws Exception {
        var event = alarm(1, true); events.add(event);
        poll(); // cursor
        deferAt = 2; poll(); // pending read succeeds, actual archive transaction is delayed
        assertTrue(memory.written.isEmpty());
        assertTrue(history.history(world, "village", 16).isEmpty());
        release(); // archive commits before any recipient write
        assertEquals(2, memory.written.size());
        assertEquals(1, history.history(world, "village", 16).size());
        assertEquals(new IngestionCursor(source, 1), memory.persisted.orElseThrow());
        assertTrue(history.pending(16).isEmpty());
    }

    @Test void failedSecondRecipientResumesExactArchivedFactsWhilePublisherAbsent() throws Exception {
        var event = alarm(1, true); events.add(event);
        memory.replies.add(CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED));
        memory.replies.add(CompletableFuture.failedFuture(new IllegalStateException("SQL unknown")));
        poll(); poll();
        assertTrue(memory.persisted.isEmpty()); assertEquals(List.of(event), history.pending(16));
        replay.close(); current = Optional.empty(); replay = owner();
        poll(); poll();
        assertTrue(history.pending(16).isEmpty());
        assertTrue(memory.persisted.isEmpty(), "accepted archive can project, not invent a producer acknowledgement");
        assertEquals(2, memory.unique.size(), "retry duplicates the first historical recipient");
        assertEquals(1, history.history(world, "village", 16).size());
    }

    @Test void unknownRecipientsRemainAnExplicitPendingFactAndStopCursor() throws Exception {
        events.add(alarm(1, false));
        poll(); poll();
        assertEquals(1, history.pending(16).size());
        assertTrue(memory.written.isEmpty()); assertTrue(memory.persisted.isEmpty());
        poll(); assertTrue(memory.written.isEmpty());
        assertTrue(logs.stream().anyMatch(value -> value.contains("unacknowledged")));
    }

    @Test void historicGapIsPersistedButUnreportedHoleCannotBeAcknowledged() throws Exception {
        events.add(alarm(2, true));
        poll(); poll();
        assertTrue(history.pending(16).isEmpty()); assertTrue(memory.persisted.isEmpty());
        gaps = Set.of(VillageReplayPort.Gap.PRIOR_HISTORY_UNKNOWN);
        poll();
        assertEquals(2, memory.persisted.orElseThrow().sequence());
        assertEquals(1, history.history(world, "village", 16).size());
        assertTrue(logs.stream().anyMatch(value -> value.contains("PRIOR_HISTORY_UNKNOWN")));
    }

    @Test void closeDuringStorageDoesNotPublishNewMemoryOrCursor() throws Exception {
        events.add(alarm(1, true)); poll();
        deferAt = 2; poll();
        replay.close(); release();
        assertTrue(memory.written.isEmpty()); assertTrue(memory.persisted.isEmpty());
        assertEquals(1, history.pending(16).size(), "committed archive remains resumable after stopped callback");
    }

    @Test void absentOrReplacedPublisherAndUnconfirmedWorldFailClosed() throws Exception {
        var event = alarm(1, true); events.add(event);
        validWorld = false; poll(); poll();
        assertTrue(history.history(world, "village", 16).isEmpty());
        validWorld = true;
        gaps = Set.of(VillageReplayPort.Gap.SOURCE_REPLACED);
        poll(); assertTrue(memory.persisted.isEmpty());
        current = Optional.empty(); poll(); assertTrue(memory.persisted.isEmpty());
    }

    @Test void pendingRecipientCannotAdvanceCursorWhenOwnerChangesBeforeItsAcknowledgement() throws Exception {
        events.add(alarm(1, true));
        var delayedMemory = new CompletableFuture<MemoryWriteResult>(); memory.replies.add(delayedMemory);
        poll(); poll();
        assertEquals(1, history.pending(16).size()); assertTrue(memory.persisted.isEmpty());
        current = Optional.empty(); delayedMemory.complete(MemoryWriteResult.ACCEPTED); drain();
        assertTrue(memory.persisted.isEmpty());
        assertTrue(history.pending(16).isEmpty(), "actual accepted recipients remain durably projected");
    }

    @Test void lostCursorReplyReloadsCommittedPositionWithoutInventingAnotherPublication() throws Exception {
        events.add(alarm(1, true)); memory.loseSaveReply = true;
        poll(); poll();
        assertEquals(1, memory.persisted.orElseThrow().sequence());
        assertTrue(logs.stream().anyMatch(value -> value.contains("cursor_write_unacknowledged")));
        int written = memory.written.size();
        poll(); poll();
        assertEquals(written, memory.written.size());
        assertEquals(1, history.history(world, "village", 16).size());
    }

    private VillageHistoryEvent alarm(long sequence, boolean known) {
        var members = List.of(new VillageHistoryEvent.Member(UUID.randomUUID(), UUID.randomUUID()),
                new VillageHistoryEvent.Member(UUID.randomUUID(), UUID.randomUUID()));
        return new VillageHistoryEvent(source, UUID.randomUUID(), world, sequence, "village", "ALARM_RAISED",
                Instant.ofEpochSecond(10), "{\"raid\":false}", known,
                known ? Optional.of(new VillageHistoryEvent.Projection("ALARM_RAISED", Optional.empty(), Optional.empty(),
                        Optional.empty(), false, members)) : Optional.empty());
    }

    private static final class Memory implements ObservedMemoryPort {
        final List<ActorMemorySource> written = new ArrayList<>();
        final Set<UUID> unique = new HashSet<>();
        final ArrayDeque<CompletableFuture<MemoryWriteResult>> replies = new ArrayDeque<>();
        Optional<IngestionCursor> persisted = Optional.empty();
        boolean loseSaveReply;
        public CompletableFuture<MemoryWriteResult> rememberObserved(UUID actor, UUID character, ActorMemorySource source,
                String line, Optional<UUID> player, Optional<String> topic) {
            assertTrue(player.isEmpty()); assertTrue(topic.isEmpty()); written.add(source);
            if (!replies.isEmpty()) return replies.remove().thenApply(result -> {
                if (result == MemoryWriteResult.ACCEPTED) unique.add(source.sourceId()); return result;
            });
            return CompletableFuture.completedFuture(unique.add(source.sourceId()) ? MemoryWriteResult.ACCEPTED : MemoryWriteResult.DUPLICATE);
        }
        public CompletableFuture<MemoryWriteResult> rememberDeal(PlayerDealRecord ignored) { throw new AssertionError(); }
        public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumer) {
            assertEquals(VillageHistoryReplay.CONSUMER, consumer); return CompletableFuture.completedFuture(persisted);
        }
        public CompletableFuture<Void> saveCursor(String consumer, IngestionCursor cursor) {
            assertEquals(VillageHistoryReplay.CONSUMER, consumer); persisted = Optional.of(cursor);
            if (loseSaveReply) { loseSaveReply = false; return CompletableFuture.failedFuture(new IllegalStateException("lost reply")); }
            return CompletableFuture.completedFuture(null);
        }
    }
}
