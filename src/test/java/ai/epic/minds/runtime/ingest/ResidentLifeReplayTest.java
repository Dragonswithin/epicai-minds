package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.PlayerDealRecord;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

final class ResidentLifeReplayTest {
    private final UUID journal = UUID.randomUUID(), world = UUID.randomUUID();
    private final ArrayDeque<Runnable> main = new ArrayDeque<>();
    private final List<String> logs = new ArrayList<>();
    private final Memory memory = new Memory();
    private final Pages pages = new Pages();
    private ResidentReplayPort active = pages;
    private boolean onMain = true, worldCurrent = true;
    private final ResidentLifeReplay replay = new ResidentLifeReplay(() -> Optional.ofNullable(active), memory,
            main::add, () -> onMain, ignored -> worldCurrent, logs::add);

    private ResidentReplayPort.Entry entry(long sequence, boolean known) {
        UUID id = new UUID(1, sequence);
        var witnesses = List.of(new VillageLifePort.Witness(new UUID(2, 1), new UUID(3, 1)),
                new VillageLifePort.Witness(new UUID(2, 2), new UUID(3, 2)));
        var happening = new VillageLifePort.Happening("resident/" + journal + "/" + id, VillageLifePort.Kind.DIED, "village",
                Optional.of(new UUID(4, sequence)), Optional.of("Ada"), Optional.empty(), Optional.of("lava"),
                false, Instant.EPOCH, witnesses);
        return new ResidentReplayPort.Entry(sequence, id, world, known, known ? Optional.of(happening) : Optional.empty());
    }

    private void drain() { while (!main.isEmpty()) main.remove().run(); }
    private void ready() { replay.poll(); drain(); }

    @Test
    void noCursorBeforeAllRecipientWritesAndItsOwnSaveAcknowledgement() {
        ready();
        var first = new CompletableFuture<MemoryWriteResult>();
        var second = new CompletableFuture<MemoryWriteResult>();
        memory.replies.add(first); memory.replies.add(second);
        memory.saveReply = new CompletableFuture<>();
        replay.poll(); replay.poll();
        assertEquals(1, pages.reads);
        assertEquals(1, memory.sources.size());
        first.complete(MemoryWriteResult.ACCEPTED);
        assertEquals(2, memory.sources.size());
        assertTrue(memory.saved.isEmpty());
        second.complete(MemoryWriteResult.DUPLICATE);
        drain();
        assertEquals(List.of(new IngestionCursor(journal, 1)), memory.saved);
        replay.poll(); assertEquals(1, pages.reads);
        memory.saveReply.complete(null); drain();
        replay.poll();
        assertEquals(Optional.of(new IngestionCursor(journal, 1)), pages.lastAfter);
    }

    @Test
    void partialWriteFailureRetriesExactSourcesAndNeverAdvancesPrematurely() {
        ready();
        memory.replies.add(CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED));
        memory.replies.add(CompletableFuture.failedFuture(new IllegalStateException("SQL unavailable")));
        replay.poll(); drain();
        assertTrue(memory.saved.isEmpty());
        memory.replies.add(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        replay.poll(); drain();
        assertEquals(memory.sources.get(0), memory.sources.get(2));
        assertEquals(memory.sources.get(1), memory.sources.get(3));
        assertEquals(List.of(new IngestionCursor(journal, 1)), memory.saved);
    }

    @Test
    void unknownSaveReplyReloadsActualCursorRatherThanReissuingFromAnInventedPosition() {
        ready();
        memory.saveReply = CompletableFuture.failedFuture(new IllegalStateException("lost save reply"));
        memory.persistOnSave = true;
        replay.poll(); drain();
        assertEquals(2, memory.sources.size());
        replay.poll(); drain();
        assertEquals(2, memory.loads);
        replay.poll(); drain();
        assertEquals(2, memory.sources.size());
        assertEquals(Optional.of(new IngestionCursor(journal, 1)), pages.lastAfter);
    }

    @Test
    void unknownHistoricalMembersAndWorldNeverComeFromCurrentRosterOrAdvance() {
        ready();
        pages.entries = List.of(entry(1, false));
        replay.poll(); drain();
        assertTrue(memory.sources.isEmpty()); assertTrue(memory.saved.isEmpty());
        pages.entries = List.of(entry(1, true));
        worldCurrent = false;
        replay.poll(); drain();
        assertTrue(memory.sources.isEmpty()); assertTrue(memory.saved.isEmpty());
        assertTrue(logs.stream().anyMatch(line -> line.contains("historical_membership_unknown")));
        assertTrue(logs.stream().anyMatch(line -> line.contains("historical_world_unconfirmed")));
    }

    @Test
    void aKnownPrefixStopsBeforeUnknownRecipientsInsteadOfSkippingTheirPosition() {
        ready();
        pages.entries = List.of(entry(1, true), entry(2, false));
        replay.poll(); drain();
        assertEquals(List.of(new IngestionCursor(journal, 1)), memory.saved);
        replay.poll(); drain();
        assertEquals(2, memory.sources.size());
        assertEquals(1, memory.saved.size());
    }

    @Test
    void declaredHistoricalLossNeverCreatesAFakeEventAndUnreportedMissingPositionsRefuse() {
        ready();
        pages.entries = List.of(entry(2, true));
        replay.poll(); drain();
        assertTrue(memory.sources.isEmpty()); assertTrue(memory.saved.isEmpty());
        pages.gaps = Set.of(ResidentReplayPort.Gap.PRIOR_HISTORY_UNKNOWN);
        replay.poll(); drain();
        assertEquals(2, memory.sources.size());
        assertEquals(List.of(new IngestionCursor(journal, 2)), memory.saved);
        assertTrue(logs.stream().anyMatch(line -> line.contains("historical_gap_confirmed_only")));
    }

    @Test
    void changedServiceSourceOrClosureCannotAcknowledgeAnOldInflightPage() {
        ready();
        var reply = new CompletableFuture<MemoryWriteResult>(); memory.replies.add(reply);
        replay.poll();
        active = new Pages();
        reply.complete(MemoryWriteResult.ACCEPTED); drain();
        assertTrue(memory.saved.isEmpty());
        active = pages;
        var later = new CompletableFuture<MemoryWriteResult>(); memory.replies.add(later);
        replay.poll();
        replay.close(); later.complete(MemoryWriteResult.ACCEPTED); drain();
        assertTrue(memory.saved.isEmpty());
        int reads = pages.reads; replay.poll(); assertEquals(reads, pages.reads);
    }

    @Test
    void offThreadUnavailableAndReplacedSourcesNeverReadOrWriteAsEmptyHistory() {
        ready(); onMain = false;
        replay.poll(); assertEquals(0, pages.reads);
        onMain = true; pages.unavailable = true;
        replay.poll(); drain(); assertTrue(memory.saved.isEmpty());
        pages.unavailable = false; pages.gaps = Set.of(ResidentReplayPort.Gap.SOURCE_REPLACED);
        replay.poll(); drain(); assertTrue(memory.sources.isEmpty()); assertTrue(memory.saved.isEmpty());
    }

    private final class Pages implements ResidentReplayPort {
        List<Entry> entries = List.of(entry(1, true));
        Set<Gap> gaps = Set.of();
        Optional<IngestionCursor> lastAfter;
        int reads;
        boolean unavailable;
        public Optional<Page> replay(Optional<IngestionCursor> after, int limit) {
            assertTrue(onMain); reads++; lastAfter = after;
            if (unavailable) return Optional.empty();
            long head = entries.isEmpty() ? 0 : entries.getLast().sequence();
            var found = entries.stream().filter(entry -> entry.sequence() > after.map(IngestionCursor::sequence).orElse(0L))
                    .limit(limit).toList();
            long next = found.isEmpty() ? after.map(IngestionCursor::sequence).orElse(0L) : found.getLast().sequence();
            return Optional.of(new Page(journal, found, new IngestionCursor(journal, next), 1, head, gaps));
        }
    }

    private static final class Memory implements ObservedMemoryPort {
        final List<ActorMemorySource> sources = new ArrayList<>();
        final List<IngestionCursor> saved = new ArrayList<>();
        final ArrayDeque<CompletableFuture<MemoryWriteResult>> replies = new ArrayDeque<>();
        Optional<IngestionCursor> persisted = Optional.empty();
        CompletableFuture<Void> saveReply = CompletableFuture.completedFuture(null);
        boolean persistOnSave;
        int loads;
        public CompletableFuture<MemoryWriteResult> rememberObserved(UUID actor, UUID character,
                ActorMemorySource source, String summary, Optional<UUID> player, Optional<String> topic) {
            assertTrue(player.isEmpty()); sources.add(source);
            return replies.isEmpty() ? CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED) : replies.remove();
        }
        public CompletableFuture<MemoryWriteResult> rememberDeal(PlayerDealRecord deal) { throw new AssertionError(); }
        public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumer) {
            assertEquals(ResidentLifeReplay.CONSUMER, consumer); loads++;
            return CompletableFuture.completedFuture(persisted);
        }
        public CompletableFuture<Void> saveCursor(String consumer, IngestionCursor cursor) {
            saved.add(cursor);
            if (persistOnSave || !saveReply.isCompletedExceptionally()) persisted = Optional.of(cursor);
            return saveReply;
        }
    }
}
