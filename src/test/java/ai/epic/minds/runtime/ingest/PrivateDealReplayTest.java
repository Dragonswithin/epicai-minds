package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.PlayerDealRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Checks persistence-before-cursor and restart/retry handling of Villagers' independent private gift and settled-merchant pages. */
final class PrivateDealReplayTest {
    private final UUID world = UUID.randomUUID();
    private final UUID sourceId = UUID.randomUUID();
    private final ObservedMemoryPort memory = mock(ObservedMemoryPort.class);
    private final PrivateDealReplay.Source source = mock(PrivateDealReplay.Source.class);
    private final List<String> problems = new ArrayList<>();
    private final IngestionCursor next = new IngestionCursor(sourceId, 1);
    private final PlayerDealRecord gift = PlayerDealRecord.receivedGift(UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH, List.of(new PlayerDealRecord.Item("minecraft:bread", 2))).orElseThrow();
    private final PrivateDealReplay.Page page = new PrivateDealReplay.Page(next,
            List.of(new PrivateDealReplay.Entry(world, gift)), Set.of());
    private final PrivateDealReplay replay = new PrivateDealReplay(PrivateDealReplay.Ledger.GIFTS, source, memory, world::equals, Runnable::run, () -> true, problems::add);

    @Test void aPendingWritePreventsAPageAdvanceAndReplayAcceptsItsExistingOperation() {
        var held = new CompletableFuture<MemoryWriteResult>();
        when(memory.loadCursor(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        when(source.after(Optional.empty(), PrivateDealReplay.PAGE_SIZE)).thenReturn(Optional.of(page));
        when(memory.rememberDeal(gift)).thenReturn(held).thenReturn(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        when(memory.saveCursor(PrivateDealReplay.Ledger.GIFTS.consumer, next)).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException("storage unavailable"))).thenReturn(CompletableFuture.completedFuture(null));

        replay.poll();
        replay.poll();
        replay.poll();
        verify(source, times(1)).after(any(), anyInt());
        verify(memory, never()).saveCursor(anyString(), any());
        held.complete(MemoryWriteResult.ACCEPTED);
        assertFalse(problems.isEmpty());
        replay.close();
        var reopened = new PrivateDealReplay(PrivateDealReplay.Ledger.GIFTS, source, memory, world::equals, Runnable::run, () -> true, problems::add);
        reopened.poll();
        reopened.poll();
        verify(memory, times(2)).rememberDeal(gift);
        verify(memory, times(2)).saveCursor(PrivateDealReplay.Ledger.GIFTS.consumer, next);
        when(source.after(Optional.of(next), PrivateDealReplay.PAGE_SIZE)).thenReturn(Optional.of(new PrivateDealReplay.Page(next, List.of(), Set.of())));
        reopened.poll();
        verify(memory, times(2)).rememberDeal(gift);
        verify(memory, never()).rememberObserved(any(), any(), any(), anyString(), any(), any());
    }

    @Test void theTwoStreamsKeepTheirOriginalCheckpointsAndRejectAWrongKindOfDeal() {
        var sale = new PlayerDealRecord(UUID.randomUUID(), gift.actorId(), gift.memoryIdentity(), gift.playerId(), Instant.EPOCH,
                List.of(new PlayerDealRecord.Item("minecraft:bread", 3)), List.of(new PlayerDealRecord.Item("minecraft:emerald", 2)),
                "A player bought 3 bread from me for 2 emerald.");
        var merchantSource = mock(PrivateDealReplay.Merchants.class);
        var merchants = new PrivateDealReplay(PrivateDealReplay.Ledger.MERCHANTS, merchantSource, memory,
                world::equals, Runnable::run, () -> true, problems::add);
        var salePage = new PrivateDealReplay.Page(next, List.of(new PrivateDealReplay.Entry(world, sale)), Set.of());
        when(memory.loadCursor(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        when(source.after(any(), anyInt())).thenReturn(Optional.of(salePage));
        when(merchantSource.after(any(), anyInt())).thenReturn(Optional.of(page)).thenReturn(Optional.of(salePage));
        when(memory.rememberDeal(sale)).thenReturn(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        when(memory.saveCursor("villagers-settled-merchants-v1", next)).thenReturn(CompletableFuture.completedFuture(null));
        replay.poll(); merchants.poll();
        replay.poll(); merchants.poll();
        verify(memory).loadCursor("villagers-accepted-gifts-v1");
        verify(memory).loadCursor("villagers-settled-merchants-v1");
        verify(memory, never()).rememberDeal(any());
        verify(memory, never()).saveCursor(anyString(), any());
        merchants.poll();
        verify(memory).rememberDeal(sale);
        verify(memory).saveCursor("villagers-settled-merchants-v1", next);
        verify(memory, never()).saveCursor(eq("villagers-accepted-gifts-v1"), any());
    }

    @Test void theExpandedGiftViewReplaysFromItsOwnCursorAndOnlyAdvancesAfterBothSourcesAreStored() {
        var unified = mock(PrivateDealReplay.Gifts.class);
        when(unified.includesGroundGifts()).thenReturn(true);
        var previousWindow = PlayerDealRecord.receivedGift(UUID.randomUUID(), gift.actorId(), gift.memoryIdentity(),
                gift.playerId(), gift.completedAt().minusSeconds(10), List.of(new PlayerDealRecord.Item("minecraft:apple", 1))).orElseThrow();
        var end = new IngestionCursor(sourceId, 2);
        var both = new PrivateDealReplay.Page(end, List.of(new PrivateDealReplay.Entry(world, previousWindow),
                new PrivateDealReplay.Entry(world, gift)), Set.of());
        when(memory.loadCursor("villagers-accepted-gifts-v2")).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        when(unified.after(Optional.empty(), PrivateDealReplay.PAGE_SIZE)).thenReturn(Optional.of(both));
        when(memory.rememberDeal(previousWindow)).thenReturn(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        var pending = new CompletableFuture<MemoryWriteResult>();
        when(memory.rememberDeal(gift)).thenReturn(pending);
        when(memory.saveCursor("villagers-accepted-gifts-v2", end)).thenReturn(CompletableFuture.completedFuture(null));
        try (var reader = new PrivateDealReplay(PrivateDealReplay.Ledger.GIFTS, unified, memory, world::equals,
                Runnable::run, () -> true, problems::add)) {
            reader.poll();
            reader.poll();
            verify(memory, never()).loadCursor("villagers-accepted-gifts-v1");
            verify(memory, never()).saveCursor(anyString(), any());
            pending.complete(MemoryWriteResult.ACCEPTED);
            verify(memory).saveCursor("villagers-accepted-gifts-v2", end);
            verify(memory, never()).saveCursor(eq("villagers-accepted-gifts-v1"), any());
            assertTrue(problems.isEmpty(), problems.toString());
        }
    }

    @Test void aCursorJumpWithoutReportedGapsCannotSkipUnknownSales() {
        var previous = new IngestionCursor(sourceId, 2);
        var jumped = new IngestionCursor(sourceId, 5);
        when(memory.loadCursor(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.of(previous)));
        when(source.after(Optional.of(previous), PrivateDealReplay.PAGE_SIZE)).thenReturn(
                Optional.of(new PrivateDealReplay.Page(jumped, List.of(), Set.of())));
        when(memory.saveCursor(anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        replay.poll(); replay.poll();
        verify(memory, never()).saveCursor(anyString(), any());
        assertTrue(problems.stream().anyMatch(line -> line.contains("unreported_history_gap")));
    }

    @Test void aGapOnlyPageAtTheSavedCursorMustBeRecordedBeforeItCanBeSkipped() {
        var gaps = Set.of(ai.epic.minds.memory.IngestionCursorStore.Gap.APPEND_UNCONFIRMED);
        var exact = new PrivateDealReplay.Page(next, List.of(), Set.of("APPEND_UNCONFIRMED"));
        when(memory.loadCursor(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.of(next)));
        when(source.after(Optional.of(next), PrivateDealReplay.PAGE_SIZE)).thenReturn(Optional.of(exact));
        when(memory.saveCursorWithGaps(PrivateDealReplay.Ledger.GIFTS.consumer, next, gaps)).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException("temporary storage interruption")))
                .thenReturn(CompletableFuture.completedFuture(null));
        replay.poll(); replay.poll(); replay.poll(); replay.poll();
        verify(memory, times(2)).saveCursorWithGaps(PrivateDealReplay.Ledger.GIFTS.consumer, next, gaps);
        verify(memory, never()).saveCursor(anyString(), any());
        verify(memory, never()).rememberDeal(any());
    }

    @Test void aNewSourceReplaysFromTheStartAndConflictingOrUnconfirmedFactsCannotAdvance() {
        var old = new IngestionCursor(UUID.randomUUID(), 85);
        when(memory.loadCursor(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.of(old)));
        var stale = new PrivateDealReplay.Page(next, List.of(new PrivateDealReplay.Entry(UUID.randomUUID(), gift)), Set.of("SOURCE_REPLACED"));
        var valid = new PrivateDealReplay.Page(next, page.entries(), Set.of("SOURCE_REPLACED"));
        when(source.after(Optional.of(old), PrivateDealReplay.PAGE_SIZE)).thenReturn(Optional.of(page))
                .thenReturn(Optional.of(stale)).thenReturn(Optional.of(valid));
        replay.poll();
        replay.poll();
        replay.poll();
        verify(memory, never()).rememberDeal(any());
        when(memory.rememberDeal(gift)).thenReturn(CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT));
        replay.poll();
        verify(memory).rememberDeal(gift);
        verify(memory, never()).saveCursor(anyString(), any());
    }
}
