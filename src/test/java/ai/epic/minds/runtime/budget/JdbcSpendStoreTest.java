package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.JdbcCharacterMemoryRepository;
import ai.epic.minds.runtime.budget.SpendTotal.Period;
import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the spend ledger SQL and its schema beside character memory, offline on H2.
 *
 * <p>Each test owns one uniquely named in-memory H2 database in PostgreSQL mode. No installed
 * PostgreSQL database, Paper server or provider is accessed, and H2 does not prove PostgreSQL's
 * advisory lock or transactional DDL.
 */
final class JdbcSpendStoreTest {
    private static final long DAY = 20_766;
    private static final long MONTH = 20_758;
    private final UUID player = UUID.randomUUID();
    private JdbcDataSource dataSource;
    private JdbcSpendStore store;

    @BeforeEach
    void createIsolatedDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:spend_ledger_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).initializeSchema();
        store = new JdbcSpendStore(dataSource);
        store.initializeSchema();
    }

    @AfterEach
    void discardIsolatedDatabase() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void incrementsAccumulateIntoOneRowPerScopeAndPeriodAndSurviveASecondStore() throws SQLException {
        store.add(List.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 250_000, 1),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, MONTH, 250_000, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, DAY, 250_000, 1)));
        store.add(List.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 100_000, 2)));
        store.add(List.of());

        JdbcSpendStore restarted = new JdbcSpendStore(dataSource);
        restarted.initializeSchema();
        assertEquals(Set.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 350_000, 3),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, MONTH, 250_000, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, DAY, 250_000, 1)),
                Set.copyOf(restarted.load(DAY, MONTH)));
    }

    @Test
    void loadReturnsOnlyTheTwoCurrentPeriods() throws SQLException {
        store.add(List.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY - 1, 9, 1),
                new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 7, 1),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, MONTH, 16, 2),
                // A month row never matches as a day, even when the two start on the same epoch day.
                new SpendTotal(Scope.ACTOR, player, Period.MONTH, DAY, 99, 9)));

        assertEquals(Set.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 7, 1),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, MONTH, 16, 2)), Set.copyOf(store.load(DAY, MONTH)));
    }

    @Test
    void pruneDeletesOnlyPeriodsThatStartedBeforeTheCutoff() throws SQLException {
        store.add(List.of(new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY - 90, 1, 1),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, MONTH - 90, 1, 1),
                new SpendTotal(Scope.PLAYER, player, Period.DAY, DAY, 1, 1)));

        assertEquals(2, store.prune(MONTH - 62));
        assertEquals(0, store.prune(MONTH - 62));
        assertEquals(1, store.load(DAY, MONTH).size());
        assertTrue(store.load(DAY - 90, MONTH - 90).isEmpty());
    }
}
