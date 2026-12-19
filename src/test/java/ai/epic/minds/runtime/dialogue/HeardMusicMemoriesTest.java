package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.MemoryWriteResult;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** No model/clock/playback fabrication: pure actual-capture, async write and incarnation controls. */
final class HeardMusicMemoriesTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final AtomicLong ticks = new AtomicLong();
    private final AtomicReference<Optional<HeardMusicMemories.Observation>> heard = new AtomicReference<>(Optional.of(song(character)));
    private final List<ActorMemoryEntry> writes = new ArrayList<>();
    private final List<String> logs = new ArrayList<>();
    private CompletableFuture<MemoryWriteResult> outcome = CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
    private final HeardMusicMemories memories = new HeardMusicMemories(() -> List.of(actor), ignored -> heard.get(),
            entry -> { writes.add(entry); return outcome; }, Runnable::run, ticks::get,
            Clock.fixed(Instant.parse("2026-11-17T07:00:00Z"), ZoneOffset.UTC), logs::add);

    @Test
    void onlyProlongedObservedMusicWritesOneBoundedAttributedFactAndNoLyrics() {
        observeThrough(560);
        assertTrue(writes.isEmpty());
        tick(600);
        assertEquals(1, writes.size());
        var entry = writes.getFirst();
        assertEquals(character, entry.memoryIdentity());
        assertEquals(Optional.of(player), entry.counterpart());
        assertEquals(Optional.of(MusicMemoryFeeling.observed(character, "rock").topic()), entry.topic());
        assertTrue(entry.summary().startsWith("A player played loud music"));
        assertFalse(entry.confidential());
        assertFalse(entry.summary().contains(player.toString()));
        observeThrough(1_200);
        assertEquals(1, writes.size(), "actor rest prevents another memory");
    }

    @Test
    void silenceAndUnknownOrLongSamplingGapsRestartExposureRatherThanInventingHearing() {
        observeThrough(400);
        heard.set(Optional.empty());
        tick(440);
        heard.set(Optional.of(song(character)));
        observeThrough(960);
        assertTrue(writes.isEmpty());
        tick(1_400);
        observeThrough(1_920);
        assertTrue(writes.isEmpty());
    }

    @Test
    void unknownSqlAcknowledgementRetriesTheExactSameSourceAndFrozenFact() {
        outcome = new CompletableFuture<>();
        observeThrough(600);
        assertEquals(1, writes.size());
        outcome.completeExceptionally(new IllegalStateException("unknown commit acknowledgement"));
        tick(1_760);
        assertEquals(1, writes.size());
        outcome = CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE);
        tick(1_800);
        assertEquals(2, writes.size());
        assertSame(writes.getFirst(), writes.getLast());
        assertTrue(logs.getLast().contains("outcome=kept"));
    }

    @Test
    void aReplacementCannotReceiveAnOldPendingObservationOrCallback() {
        outcome = new CompletableFuture<>();
        var old = outcome;
        observeThrough(600);
        UUID replacement = UUID.randomUUID();
        heard.set(Optional.of(song(replacement)));
        tick(640);
        old.complete(MemoryWriteResult.ACCEPTED);
        assertTrue(logs.isEmpty(), "late callback cannot publish a replacement's state");
        outcome = CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        for (long tick = 680; tick <= 1_240; tick += 40) {
            tick(tick);
        }
        assertEquals(2, writes.size());
        assertEquals(character, writes.getFirst().memoryIdentity());
        assertEquals(replacement, writes.getLast().memoryIdentity());
    }

    @Test
    void closingStopsAdmissionAndLateCallbackWithoutCancellingAcceptedSql() {
        outcome = new CompletableFuture<>();
        observeThrough(600);
        memories.close();
        outcome.complete(MemoryWriteResult.ACCEPTED);
        assertFalse(outcome.isCancelled());
        tick(1_200);
        assertEquals(1, writes.size());
        assertTrue(logs.isEmpty());
    }

    @Test
    void musicMetadataIsBoundedAndQuietMusicDoesNotQualify() {
        assertThrows(IllegalArgumentException.class, () -> new HeardMusicMemories.Observation(actor, character,
                "Song", "Artist", "rock", 0.39, Optional.empty()));
        var huge = new HeardMusicMemories.Observation(actor, character, "Note ".repeat(80) + "\n",
                "Artist\r".repeat(100), "Genre\t".repeat(100), 0.7, Optional.empty());
        assertTrue(huge.title().length() <= 100);
        assertFalse(huge.title().contains("\n"));
        heard.set(Optional.of(huge));
        observeThrough(600);
        assertTrue(writes.getFirst().summary().length() <= ActorMemoryEntry.MAX_SUMMARY_CHARACTERS);
        assertTrue(writes.getFirst().counterpart().isEmpty());
    }

    private HeardMusicMemories.Observation song(UUID incarnation) {
        return new HeardMusicMemories.Observation(actor, incarnation, "A Song", "An Artist", "rock", 0.6,
                Optional.of(player));
    }

    private void observeThrough(long end) {
        for (long tick = ticks.get(); tick <= end; tick += 40) {
            tick(tick);
        }
    }

    private void tick(long value) {
        ticks.set(value);
        memories.poll();
    }
}
