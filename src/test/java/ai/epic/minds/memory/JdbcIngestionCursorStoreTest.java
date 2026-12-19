package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the ingestion cursor SQL and its schema beside character memory, offline on H2.
 *
 * <p>Each test owns one uniquely named in-memory H2 database in PostgreSQL mode. No installed
 * PostgreSQL database, Paper server or Core runtime is accessed.
 */
final class JdbcIngestionCursorStoreTest {
    private JdbcDataSource dataSource;
    private JdbcIngestionCursorStore store;

    @BeforeEach
    void createIsolatedDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:ingestion_cursor_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).initializeSchema();
        store = new JdbcIngestionCursorStore(dataSource);
        store.initializeSchema();
    }

    @AfterEach
    void discardIsolatedDatabase() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void savedCursorIsReplacedAndSurvivesASecondStore() throws SQLException {
        assertEquals(Optional.empty(), store.load("core-events"));
        UUID run = UUID.randomUUID();
        store.save("core-events", new IngestionCursor(run, 3));
        store.save("core-events", new IngestionCursor(run, 9));

        JdbcIngestionCursorStore restarted = new JdbcIngestionCursorStore(dataSource);
        restarted.initializeSchema();
        assertEquals(Optional.of(new IngestionCursor(run, 9)), restarted.load("core-events"));
        assertEquals(Optional.empty(), restarted.load("other-consumer"));
    }

    @Test
    void aRestartKeepsSourceScopedGapCoverageWithoutDuplicatingEveryPoll() throws SQLException {
        UUID run = UUID.randomUUID();
        var gap = java.util.Set.of(IngestionCursorStore.Gap.APPEND_UNCONFIRMED);
        var replacement = UUID.randomUUID();
        String gifts = "villagers-accepted-gifts-v1";
        String sales = "villagers-settled-merchants-v1";
        store.saveWithGaps(gifts, new IngestionCursor(run, 3), gap);
        var restarted = new JdbcIngestionCursorStore(dataSource);
        restarted.initializeSchema();
        restarted.saveWithGaps(gifts, new IngestionCursor(run, 3), gap);
        restarted.saveWithGaps(gifts, new IngestionCursor(run, 8), gap);
        restarted.saveWithGaps(sales, new IngestionCursor(run, 4), gap);
        restarted.saveWithGaps(gifts, new IngestionCursor(replacement, 0), java.util.Set.of(IngestionCursorStore.Gap.SOURCE_REPLACED));
        assertEquals(Optional.of(new IngestionCursor(replacement, 0)), restarted.load(gifts));
        assertEquals(Optional.of(new IngestionCursor(run, 4)), restarted.load(sales));
        try (Connection c = dataSource.getConnection(); var statement = c.createStatement();
                var rows = statement.executeQuery("SELECT consumer_id,reason,first_observed_through,last_observed_through "
                        + "FROM epicai_minds_ingestion_gaps ORDER BY consumer_id,reason")) {
            var seen = new java.util.ArrayList<String>();
            while (rows.next()) { seen.add(rows.getString(1) + "/" + rows.getString(2) + "/" + rows.getLong(3) + "/" + rows.getLong(4)); }
            assertEquals(java.util.List.of(gifts + "/APPEND_UNCONFIRMED/3/8", gifts + "/SOURCE_REPLACED/0/0",
                    sales + "/APPEND_UNCONFIRMED/4/4"), seen);
        }
    }

    @Test
    void failedCursorCommitRollsBackTheGapEvidenceToo() throws SQLException {
        UUID run = UUID.randomUUID();
        store.save("merchant", new IngestionCursor(run, 1));
        try (Connection c = dataSource.getConnection(); var statement = c.createStatement()) {
            statement.execute("ALTER TABLE epicai_minds_ingestion_cursors ADD CHECK (event_sequence < 2)");
        }
        assertThrows(SQLException.class, () -> store.saveWithGaps("merchant", new IngestionCursor(run, 2),
                java.util.Set.of(IngestionCursorStore.Gap.RETAINED_HISTORY_GAP)));
        assertEquals(Optional.of(new IngestionCursor(run, 1)), store.load("merchant"));
        try (Connection c = dataSource.getConnection(); var statement = c.createStatement();
                var rows = statement.executeQuery("SELECT count(*) FROM epicai_minds_ingestion_gaps")) {
            rows.next(); assertEquals(0, rows.getInt(1));
        }
    }

    @Test
    void consumerIdsAreBounded() {
        assertThrows(IllegalArgumentException.class, () -> store.load(""));
        assertThrows(IllegalArgumentException.class, () -> store.save("x".repeat(49), new IngestionCursor(UUID.randomUUID(), 0)));
    }
}
