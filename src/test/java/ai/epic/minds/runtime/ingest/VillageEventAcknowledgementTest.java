package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.JdbcCharacterMemoryRepository;
import ai.epic.minds.memory.MemoryWriteResult;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

final class VillageEventAcknowledgementTest {
    private static final Instant AT = Instant.parse("2026-11-17T08:00:30Z");
    private final VillageLifePort.Witness first = new VillageLifePort.Witness(UUID.randomUUID(), UUID.randomUUID());
    private final VillageLifePort.Witness second = new VillageLifePort.Witness(UUID.randomUUID(), UUID.randomUUID());
    private final ObservedMemoryPort memory = mock(ObservedMemoryPort.class);
    private final List<String> log = new ArrayList<>();
    private final VillageEventMemories writer = new VillageEventMemories(memory, log::add);

    private VillageLifePort.Happening event(VillageLifePort.Kind kind, Instant at) {
        return new VillageLifePort.Happening("source/1", kind, "village", Optional.of(second.characterId()),
                Optional.of("Ada"), Optional.empty(), Optional.of(kind == VillageLifePort.Kind.HOSTILE_KILLED
                ? "minecraft:zombie" : "lava"), false, at, List.of(first, second));
    }

    @Test
    void noAcknowledgementOrLogBeforeAllIntendedSqlRepliesAndOnlyOneWriteIsOutstanding() {
        var a = new CompletableFuture<MemoryWriteResult>();
        var b = new CompletableFuture<MemoryWriteResult>();
        when(memory.rememberObserved(any(), any(), any(), any(), any(), any())).thenReturn(a).thenReturn(b);
        // Alarm concerns both recipients; death intentionally excludes its dead subject.
        var happening = new VillageLifePort.Happening("source/1", VillageLifePort.Kind.ALARM_ENDED,
                "village", Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false, AT,
                List.of(first, second));
        var acknowledged = writer.happened(happening);
        assertFalse(acknowledged.isDone());
        verify(memory, times(1)).rememberObserved(any(), any(), any(), any(), any(), any());
        a.complete(MemoryWriteResult.ACCEPTED);
        verify(memory, times(2)).rememberObserved(any(), any(), any(), any(), any(), any());
        assertFalse(acknowledged.isDone());
        assertTrue(log.isEmpty());
        b.complete(MemoryWriteResult.DUPLICATE);
        acknowledged.join();
        assertEquals(List.of("Village event memories: kind=alarm_ended witnesses=1 village=village"), log);
    }

    @Test
    void rejectedUnknownAndConflictingWritesNeverAuthorizeCursorAdvance() {
        for (var rejected : List.of(MemoryWriteResult.SOURCE_CONFLICT, MemoryWriteResult.STALE_BINDING)) {
            when(memory.rememberObserved(any(), any(), any(), any(), any(), any()))
                    .thenReturn(CompletableFuture.completedFuture(rejected));
            AtomicBoolean advanced = new AtomicBoolean();
            var ack = writer.happened(event(VillageLifePort.Kind.DIED, AT));
            ack.thenRun(() -> advanced.set(true));
            assertThrows(CompletionException.class, ack::join);
            assertFalse(advanced.get());
        }
        when(memory.rememberObserved(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new SQLException("unknown commit acknowledgement")));
        assertThrows(CompletionException.class, () -> writer.happened(event(VillageLifePort.Kind.DIED, AT)).join());
        assertTrue(log.isEmpty());
    }

    @Test
    void aPartialSqlFailureCanReplayWithoutDuplicatingAlreadyCommittedRecipients() throws SQLException {
        var data = database();
        var repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
        when(memory.rememberObserved(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            try {
                return CompletableFuture.completedFuture(repository.remember(new ActorMemoryEntry(call.getArgument(0),
                        call.getArgument(1), call.getArgument(2), call.getArgument(3), AT), 32));
            } catch (SQLException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        });
        try (var connection = data.getConnection(); var sql = connection.createStatement()) {
            sql.execute("ALTER TABLE epicai_minds_character_memories ADD CONSTRAINT second_recipient_fails"
                    + " CHECK(memory_identity <> '" + second.characterId() + "')");
        }
        var happening = event(VillageLifePort.Kind.HOSTILE_KILLED, AT);
        assertThrows(CompletionException.class, () -> writer.happened(happening).join());
        try (var connection = data.getConnection(); var sql = connection.createStatement()) {
            try (var rows = sql.executeQuery("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts")) {
                assertTrue(rows.next()); assertEquals(1, rows.getInt(1));
            }
            sql.execute("ALTER TABLE epicai_minds_character_memories DROP CONSTRAINT second_recipient_fails");
        }
        writer.happened(happening).join();
        writer.happened(happening).join();
        try (var connection = data.getConnection(); var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts")) {
            assertTrue(rows.next()); assertEquals(2, rows.getInt(1));
        }
    }

    @Test
    void aSecondCoalescedKillWithinTheHourMustBeAnActualSqlDuplicateNotASourceConflict() throws SQLException {
        var data = database();
        var repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
        when(memory.rememberObserved(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            try {
                return CompletableFuture.completedFuture(repository.remember(new ActorMemoryEntry(call.getArgument(0),
                        call.getArgument(1), call.getArgument(2), call.getArgument(3), AT), 32));
            } catch (SQLException failure) { return CompletableFuture.failedFuture(failure); }
        });
        writer.happened(event(VillageLifePort.Kind.HOSTILE_KILLED, AT)).join();
        writer.happened(event(VillageLifePort.Kind.HOSTILE_KILLED, AT.plusSeconds(300))).join();
        try (var connection = data.getConnection(); var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts")) {
            assertTrue(rows.next()); assertEquals(2, rows.getInt(1));
        }
    }

    private static JdbcDataSource database() {
        var data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return data;
    }
}
