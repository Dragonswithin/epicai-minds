package ai.epic.minds.memory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * PostgreSQL store for character sheets, sharing the character-memory pool.
 *
 * <p>{@code src/main/resources/memory/persona-v1.sql} is the additive schema authority, installed
 * under its own advisory key (4) with {@link JdbcTransactions}. {@link #save} looks for the
 * character's row and inserts only when there is none, in one transaction; {@link #newest} reads the
 * latest-written sheets in one query, for the plugin to hold in memory from its start; the single storage
 * worker is the only writer, and the primary key refuses a second row should that ever change.
 * This store never closes the pool; the character-memory repository owns its closer. Every method
 * blocks on JDBC.
 */
public final class JdbcPersonaStore implements PersonaStore {
    private static final String SCHEMA_RESOURCE = "/memory/persona-v1.sql";
    private static final int SCHEMA_LOCK_KEY = 4;
    private final DataSource dataSource;

    public JdbcPersonaStore(DataSource dataSource) {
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
                                + " WHERE schema_id = 'persona'")) {
                    if (!version.next() || version.getInt(1) != 1) {
                        throw new SQLException("Unsupported character sheet schema version.");
                    }
                }
            }
            return null;
        });
    }

    @Override
    public Optional<PersonaSheet> load(UUID characterId) throws SQLException {
        Objects.requireNonNull(characterId, "characterId");
        return JdbcTransactions.run(dataSource, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT sheet FROM epicai_minds_personas WHERE character_id = ?")) {
                select.setObject(1, characterId);
                try (ResultSet row = select.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    try {
                        return Optional.of(PersonaSheet.fromJson(row.getString(1)));
                    } catch (IllegalArgumentException invalid) {
                        throw new SQLException("The stored character sheet is not a valid sheet.", invalid);
                    }
                }
            }
        });
    }

    @Override
    public Map<UUID, PersonaSheet> newest(int limit) throws SQLException {
        if (limit < 1) {
            throw new IllegalArgumentException("Read at least one sheet.");
        }
        return JdbcTransactions.run(dataSource, connection -> {
            Map<UUID, PersonaSheet> sheets = new LinkedHashMap<>();
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT character_id, sheet FROM epicai_minds_personas ORDER BY written_at DESC LIMIT ?")) {
                select.setInt(1, limit);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        try {
                            sheets.put(rows.getObject(1, UUID.class), PersonaSheet.fromJson(rows.getString(2)));
                        } catch (IllegalArgumentException invalid) {
                            // Left for the character's own read, which fails on it instead of seeing none.
                        }
                    }
                }
            }
            return sheets;
        });
    }

    @Override
    public boolean save(UUID characterId, PersonaSheet sheet, String model, Instant writtenAt) throws SQLException {
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(sheet, "sheet");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(writtenAt, "writtenAt");
        return JdbcTransactions.run(dataSource, connection -> {
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT 1 FROM epicai_minds_personas WHERE character_id = ?")) {
                select.setObject(1, characterId);
                try (ResultSet row = select.executeQuery()) {
                    if (row.next()) {
                        return false;
                    }
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO epicai_minds_personas (character_id, sheet, model, written_at) VALUES (?, ?, ?, ?)")) {
                insert.setObject(1, characterId);
                insert.setString(2, sheet.toJson());
                insert.setString(3, model);
                insert.setTimestamp(4, Timestamp.from(writtenAt));
                insert.executeUpdate();
            }
            return true;
        });
    }
}
