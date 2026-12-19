package ai.epic.minds.memory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * Shared JDBC transaction and additive-schema mechanics for EpicAI-Minds' PostgreSQL stores.
 *
 * <p>{@link JdbcCharacterMemoryRepository}, {@link JdbcIngestionCursorStore} and the spend store
 * ({@code ai.epic.minds.runtime.budget.JdbcSpendStore}) use the same rules, which is why this
 * helper is public. {@link #run} commits on success. On a SQL, runtime or error failure it rolls back and
 * rethrows. If rollback itself fails, it aborts the connection and never restores auto-commit,
 * since that could commit an uncertain transaction. {@link #lockSchemaInstallation} takes a
 * transaction-scoped PostgreSQL advisory lock in namespace {@code 0x454d434d}, one key per
 * schema, and rejects products other than PostgreSQL and offline H2. Every method blocks and
 * belongs on the caller's storage worker. No method logs SQL values or credentials.
 */
public final class JdbcTransactions {
    private static final int SCHEMA_LOCK_NAMESPACE = 0x454d434d;

    private JdbcTransactions() {
    }

    /** Runs one unit of work in a transaction on a fresh pooled connection. */
    public static <T> T run(DataSource dataSource, Work<T> operation) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            Throwable primaryFailure = null;
            boolean safeToRestoreAutoCommit = true;
            try {
                connection.setAutoCommit(false);
                T result = operation.execute(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                primaryFailure = failure;
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    safeToRestoreAutoCommit = false;
                    failure.addSuppressed(rollbackFailure);
                    try {
                        connection.abort(Runnable::run);
                    } catch (SQLException | RuntimeException abortFailure) {
                        failure.addSuppressed(abortFailure);
                    }
                }
                throw failure;
            } finally {
                if (safeToRestoreAutoCommit) {
                    try {
                        connection.setAutoCommit(originalAutoCommit);
                    } catch (SQLException restoreFailure) {
                        if (primaryFailure == null) {
                            throw restoreFailure;
                        }
                        primaryFailure.addSuppressed(restoreFailure);
                    }
                }
            }
        }
    }

    /** Serializes PostgreSQL schema installers for one schema key; H2 verification skips the lock. */
    public static void lockSchemaInstallation(Connection connection, int key) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        if ("H2".equals(product)) {
            return;
        }
        if (!"PostgreSQL".equals(product)) {
            throw new SQLException("Character memory requires PostgreSQL or offline H2 verification.");
        }
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
            lock.setInt(1, SCHEMA_LOCK_NAMESPACE);
            lock.setInt(2, key);
            try (ResultSet result = lock.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Character memory schema lock returned no result.");
                }
            }
        }
    }

    /** Reads a bundled SQL script without its {@code --} comment lines. */
    public static String readScript(String resource) throws SQLException {
        try (InputStream source = JdbcTransactions.class.getResourceAsStream(resource)) {
            if (source == null) {
                throw new SQLException("Character memory schema resource is missing.");
            }
            return new String(source.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.stripLeading().startsWith("--"))
                    .reduce("", (all, line) -> all + line + "\n");
        } catch (IOException failure) {
            throw new SQLException("Could not read character memory schema resource.", failure);
        }
    }

    /** Transaction-local work whose checked failures trigger rollback before the connection closes. */
    @FunctionalInterface
    public interface Work<T> {
        T execute(Connection connection) throws SQLException;
    }
}
