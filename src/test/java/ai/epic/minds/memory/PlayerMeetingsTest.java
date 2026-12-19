package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class PlayerMeetingsTest {
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final Instant at = Instant.parse("2026-11-17T08:00:00.123456789Z");
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach
    void setup() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
    }

    @Test
    void unnamedContactSurvivesPruningAndRestartWithFirstBodyProvenance() throws SQLException {
        var meeting = new PlayerMeeting(UUID.randomUUID(), actor, character, player, at);
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberMeeting(meeting));
        for (int i = 0; i < 3; i++) {
            repository.remember(new ActorMemoryEntry(actor, character,
                    new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, at),
                    "A fox passed.", at), 1);
        }
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberMeeting(
                new PlayerMeeting(UUID.randomUUID(), UUID.randomUUID(), character, player, at.plusSeconds(2))));
        var metadata = repository.recall(character, 1, Set.of(player)).stream()
                .filter(entry -> entry.topic().filter(PlayerMeeting.TOPIC::equals).isPresent()).findFirst().orElseThrow();
        assertEquals(actor, metadata.actorId());
        assertEquals(at, metadata.committedAt());
        assertEquals(Optional.of(player), metadata.counterpart());
        assertFalse(metadata.confidential());
        assertEquals(Optional.of(Set.of(player)), repository.knownPlayerEvidence(character));
        assertTrue(repository.recall(UUID.randomUUID(), 1, Set.of(player)).isEmpty());
        assertTrue(repository.recall(character, 1, Set.of(UUID.randomUUID())).stream()
                .noneMatch(entry -> entry.topic().filter(PlayerMeeting.TOPIC::equals).isPresent()));
    }

    @Test
    void failedInsertRollsBackCharacterAndOrderThenExactRetrySucceeds() throws SQLException {
        try (var connection = data.getConnection(); var sql = connection.createStatement()) {
            sql.execute("ALTER TABLE epicai_minds_player_meetings ADD CONSTRAINT fixture_fail CHECK(commit_order < 0)");
        }
        var meeting = new PlayerMeeting(UUID.randomUUID(), actor, character, player, at);
        assertThrows(SQLException.class, () -> repository.rememberMeeting(meeting));
        try (var connection = data.getConnection(); var sql = connection.createStatement()) {
            try (var rows = sql.executeQuery("SELECT COUNT(*) FROM epicai_minds_memory_characters")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            sql.execute("ALTER TABLE epicai_minds_player_meetings DROP CONSTRAINT fixture_fail");
        }
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberMeeting(meeting));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberMeeting(meeting));
    }

    @Test
    void overCapacityNeverTruncatesIntoAnAbsenceCertificate() throws SQLException {
        for (int i = 0; i < 65; i++) {
            repository.rememberMeeting(new PlayerMeeting(UUID.randomUUID(), actor, character, UUID.randomUUID(), at));
        }
        assertEquals(Optional.empty(), repository.knownPlayerEvidence(character));
        assertThrows(IllegalArgumentException.class,
                () -> new ConversationMemory("We met.", PlayerMeeting.TOPIC, false));
    }
}
