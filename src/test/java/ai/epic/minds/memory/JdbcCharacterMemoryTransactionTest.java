package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Verifies JDBC schema-lock ordering and failed-transaction cleanup with isolated connection mocks.
 * No driver, database, worker, server, or model is started. PostgreSQL lock calls are verified at
 * the JDBC boundary; actual cross-process locking requires separate PostgreSQL acceptance.
 * Cleanup tests ensure rollback failures cannot trigger an implicit commit through auto-commit.
 */
final class JdbcCharacterMemoryTransactionTest {
    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final JdbcCharacterMemoryRepository repository =
            new JdbcCharacterMemoryRepository(dataSource, () -> {});

    @BeforeEach
    void provideConnection() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
    }

    @Test
    void postgresSchemaInstallationAcquiresTransactionLockBeforeAnyDdl() throws SQLException {
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet locked = mock(ResultSet.class);
        Statement ddl = mock(Statement.class);
        ResultSet version = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")).thenReturn(lock);
        when(lock.executeQuery()).thenReturn(locked);
        when(locked.next()).thenReturn(true);
        when(connection.createStatement()).thenReturn(ddl);
        when(ddl.executeQuery(anyString())).thenReturn(version);
        when(version.next()).thenReturn(true);
        when(version.getInt(1)).thenReturn(3); // The version the migration script leaves behind.
        PreparedStatement legacyPromises = mock(PreparedStatement.class);
        ResultSet noLegacyPromises = mock(ResultSet.class);
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.startsWith("SELECT m.* FROM epicai_minds_character_memories m")))
                .thenReturn(legacyPromises);
        when(legacyPromises.executeQuery()).thenReturn(noLegacyPromises);
        when(noLegacyPromises.next()).thenReturn(false);

        repository.initializeSchema();

        InOrder order = inOrder(connection, lock, legacyPromises);
        order.verify(connection).setAutoCommit(false);
        order.verify(lock).setInt(1, 1162691405);
        order.verify(lock).setInt(2, 1);
        order.verify(lock).executeQuery();
        order.verify(connection).createStatement();
        order.verify(legacyPromises).executeQuery();
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
        order.verify(connection).close();
        verify(connection, never()).rollback();
    }

    @Test
    void successfulRollbackRestoresAutoCommitBeforeReturningTheConnection() throws SQLException {
        SQLException operationFailure = failBeforeWrite();

        assertSame(operationFailure, assertThrows(SQLException.class, () -> repository.remember(entry(), 8)));

        InOrder order = inOrder(connection);
        order.verify(connection).setAutoCommit(false);
        order.verify(connection).rollback();
        order.verify(connection).setAutoCommit(true);
        order.verify(connection).close();
        verify(connection, never()).abort(any(Executor.class));
        verify(connection, never()).commit();
    }

    @Test
    void failedRollbackAbortsInsteadOfRestoringAutoCommit() throws SQLException {
        SQLException operationFailure = failBeforeWrite();
        SQLException rollbackFailure = new SQLException("Rollback failed");
        doThrow(rollbackFailure).when(connection).rollback();

        assertSame(operationFailure, assertThrows(SQLException.class, () -> repository.remember(entry(), 8)));

        assertEquals(List.of(rollbackFailure), List.of(operationFailure.getSuppressed()));
        InOrder order = inOrder(connection);
        order.verify(connection).rollback();
        order.verify(connection).abort(any(Executor.class));
        order.verify(connection).close();
        verify(connection, never()).setAutoCommit(true);
        verify(connection, never()).commit();
    }

    @Test
    void failedAbortPreservesBothCleanupFailuresWithoutRestoringAutoCommit() throws SQLException {
        SQLException operationFailure = failBeforeWrite();
        SQLException rollbackFailure = new SQLException("Rollback failed");
        SQLException abortFailure = new SQLException("Abort failed");
        doThrow(rollbackFailure).when(connection).rollback();
        doThrow(abortFailure).when(connection).abort(any(Executor.class));

        assertSame(operationFailure, assertThrows(SQLException.class, () -> repository.remember(entry(), 8)));

        assertEquals(List.of(rollbackFailure, abortFailure), List.of(operationFailure.getSuppressed()));
        verify(connection, never()).setAutoCommit(true);
        verify(connection).close();
        verify(connection, never()).commit();
    }

    private SQLException failBeforeWrite() throws SQLException {
        SQLException failure = new SQLException("Write failed");
        when(connection.prepareStatement(anyString())).thenThrow(failure);
        return failure;
    }

    private static ActorMemoryEntry entry() {
        return new ActorMemoryEntry(UUID.randomUUID(), UUID.randomUUID(),
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, Instant.EPOCH),
                "An observed event.", Instant.EPOCH);
    }
}
