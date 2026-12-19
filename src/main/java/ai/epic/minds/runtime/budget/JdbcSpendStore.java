package ai.epic.minds.runtime.budget;

import ai.epic.minds.memory.JdbcTransactions;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * PostgreSQL store for running spend totals, sharing the character-memory pool.
 *
 * <p>{@code src/main/resources/memory/spend-ledger-v1.sql} is the additive schema authority,
 * installed under its own advisory key (3) with {@link JdbcTransactions}. {@link #add} updates a
 * scope and period row and inserts it only when absent, inside one transaction for the whole
 * batch, since one storage worker is the only writer. This store never closes the pool; the
 * character-memory repository owns its closer. Every method blocks on JDBC.
 */
public final class JdbcSpendStore implements SpendStore {
    private static final String SCHEMA_RESOURCE = "/memory/spend-ledger-v1.sql";
    private static final int SCHEMA_LOCK_KEY = 3;
    private final DataSource dataSource;

    public JdbcSpendStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public void initializeSchema() throws SQLException {
        String schema = JdbcTransactions.readScript(SCHEMA_RESOURCE) + ";"
                + JdbcTransactions.readScript("/memory/smoke-allowance-v1.sql");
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
                                + " WHERE schema_id = 'spend-ledger'")) {
                    if (!version.next() || version.getInt(1) != 1) {
                        throw new SQLException("Unsupported spend ledger schema version.");
                    }
                }
            }
            return null;
        });
    }

    @Override
    public List<SpendTotal> load(long dayStartEpochDay, long monthStartEpochDay) throws SQLException {
        return JdbcTransactions.run(dataSource, connection -> {
            List<SpendTotal> totals = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT scope_kind, scope_id, period_kind, period_start_epoch_day, nano_usd, requests
                    FROM epicai_minds_spend_totals
                    WHERE (period_kind = 'DAY' AND period_start_epoch_day = ?)
                       OR (period_kind = 'MONTH' AND period_start_epoch_day = ?)
                    """)) {
                select.setLong(1, dayStartEpochDay);
                select.setLong(2, monthStartEpochDay);
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        try {
                            totals.add(new SpendTotal(SpendTotal.Scope.valueOf(row.getString(1)),
                                    row.getObject(2, UUID.class), SpendTotal.Period.valueOf(row.getString(3)),
                                    row.getLong(4), row.getLong(5), row.getLong(6)));
                        } catch (RuntimeException invalid) {
                            throw new SQLException("The spend ledger contains an invalid stored total.", invalid);
                        }
                    }
                }
            }
            return List.copyOf(totals);
        });
    }

    @Override
    public void add(List<SpendTotal> increments) throws SQLException {
        List<SpendTotal> batch = List.copyOf(increments);
        if (batch.isEmpty()) {
            return;
        }
        JdbcTransactions.run(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE epicai_minds_spend_totals SET nano_usd = nano_usd + ?, requests = requests + ?
                    WHERE scope_kind = ? AND scope_id = ? AND period_kind = ? AND period_start_epoch_day = ?
                    """);
                 PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO epicai_minds_spend_totals
                        (nano_usd, requests, scope_kind, scope_id, period_kind, period_start_epoch_day)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                for (SpendTotal increment : batch) {
                    bind(update, increment);
                    if (update.executeUpdate() == 0) {
                        bind(insert, increment);
                        insert.executeUpdate();
                    }
                }
            }
            return null;
        });
    }

    @Override
    public int prune(long beforeEpochDay) throws SQLException {
        return JdbcTransactions.run(dataSource, connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM epicai_minds_spend_totals WHERE period_start_epoch_day < ?")) {
                delete.setLong(1, beforeEpochDay);
                return delete.executeUpdate();
            }
        });
    }

    private static void bind(PreparedStatement statement, SpendTotal total) throws SQLException {
        statement.setLong(1, total.nanoUsd());
        statement.setLong(2, total.requests());
        statement.setString(3, total.scope().name());
        statement.setObject(4, total.scopeId());
        statement.setString(5, total.period().name());
        statement.setLong(6, total.periodStartEpochDay());
    }
}
