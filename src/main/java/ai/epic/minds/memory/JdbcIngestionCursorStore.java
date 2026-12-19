package ai.epic.minds.memory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * PostgreSQL store for per-consumer ingestion cursors, sharing the character-memory pool.
 *
 * <p>{@code src/main/resources/memory/ingestion-cursor-v1.sql} is the additive schema authority.
 * It is installed under its own advisory key (2) with {@link JdbcTransactions}. A save updates
 * the consumer's row and inserts it only when absent, inside one transaction, since a single
 * storage worker is the only writer. Private history pages commit source-qualified gap observations
 * in the same transaction as their cursor, preserving known limitations across restart. This store never closes the pool; the character-memory
 * repository owns its closer. Consumer ids are 1..48 characters.
 */
public final class JdbcIngestionCursorStore implements IngestionCursorStore {
    private static final String SCHEMA_RESOURCE = "/memory/ingestion-cursor-v1.sql";
    private static final int SCHEMA_LOCK_KEY = 2;
    private final DataSource dataSource;

    public JdbcIngestionCursorStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public void initializeSchema() throws SQLException {
        String schema = JdbcTransactions.readScript(SCHEMA_RESOURCE);
        JdbcTransactions.run(dataSource, connection -> {
            JdbcTransactions.lockSchemaInstallation(connection, SCHEMA_LOCK_KEY);
            try (Statement statement = connection.createStatement()) {
                for (String sql : schema.split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql);
                    }
                }
                try (ResultSet version = statement.executeQuery(
                        "SELECT schema_version FROM epicai_minds_character_memory_schema"
                                + " WHERE schema_id = 'ingestion-cursor'")) {
                    if (!version.next() || version.getInt(1) != 1) {
                        throw new SQLException("Unsupported ingestion cursor schema version.");
                    }
                }
            }
            return null;
        });
    }

    @Override
    public Optional<IngestionCursor> load(String consumerId) throws SQLException {
        String consumer = requireConsumer(consumerId);
        return JdbcTransactions.run(dataSource, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT run_id, event_sequence FROM epicai_minds_ingestion_cursors WHERE consumer_id = ?")) {
                select.setString(1, consumer);
                try (ResultSet row = select.executeQuery()) {
                    return row.next()
                            ? Optional.of(new IngestionCursor(row.getObject(1, UUID.class), row.getLong(2)))
                            : Optional.empty();
                }
            }
        });
    }

    @Override
    public void save(String consumerId, IngestionCursor cursor) throws SQLException {
        saveWithGaps(consumerId, cursor, Set.of());
    }

    @Override
    public void saveWithGaps(String consumerId, IngestionCursor cursor, Set<Gap> gaps) throws SQLException {
        String consumer = requireConsumer(consumerId);
        Objects.requireNonNull(cursor, "cursor");
        var reasons = Set.copyOf(gaps);
        JdbcTransactions.run(dataSource, connection -> {
            for (Gap reason : reasons) {
                try (var update = connection.prepareStatement("UPDATE epicai_minds_ingestion_gaps SET "
                        + "first_observed_through = LEAST(first_observed_through, ?), "
                        + "last_observed_through = GREATEST(last_observed_through, ?) WHERE consumer_id=? AND run_id=? AND reason=?")) {
                    update.setLong(1, cursor.sequence()); update.setLong(2, cursor.sequence());
                    update.setString(3, consumer); update.setObject(4, cursor.runId()); update.setString(5, reason.name());
                    if (update.executeUpdate() == 1) { continue; }
                }
                try (var add = connection.prepareStatement("INSERT INTO epicai_minds_ingestion_gaps "
                        + "(consumer_id, run_id, reason, first_observed_through, last_observed_through) VALUES (?,?,?,?,?)")) {
                    add.setString(1, consumer); add.setObject(2, cursor.runId()); add.setString(3, reason.name());
                    add.setLong(4, cursor.sequence()); add.setLong(5, cursor.sequence()); add.executeUpdate();
                }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE epicai_minds_ingestion_cursors SET run_id = ?, event_sequence = ? WHERE consumer_id = ?")) {
                update.setObject(1, cursor.runId());
                update.setLong(2, cursor.sequence());
                update.setString(3, consumer);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO epicai_minds_ingestion_cursors (consumer_id, run_id, event_sequence) VALUES (?, ?, ?)")) {
                insert.setString(1, consumer);
                insert.setObject(2, cursor.runId());
                insert.setLong(3, cursor.sequence());
                insert.executeUpdate();
            }
            return null;
        });
    }

    private static String requireConsumer(String consumerId) {
        Objects.requireNonNull(consumerId, "consumerId");
        if (consumerId.isBlank() || consumerId.length() > 48) {
            throw new IllegalArgumentException("Ingestion consumer id must contain 1..48 characters.");
        }
        return consumerId;
    }
}
