package ai.epic.minds.runtime;

import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.JdbcCharacterMemoryRepository;
import ai.epic.minds.memory.JdbcIngestionCursorStore;
import ai.epic.minds.memory.JdbcMemorySummary;
import ai.epic.minds.memory.JdbcPersonaStore;
import ai.epic.minds.memory.JdbcWorldReset;
import ai.epic.minds.memory.JdbcVillageHistoryStore;
import ai.epic.minds.memory.VillageHistoryStore;
import ai.epic.minds.memory.PersonaStore;
import ai.epic.minds.runtime.budget.JdbcSpendStore;
import ai.epic.minds.runtime.budget.SpendStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * Opens the existing PostgreSQL database and transfers its pool to durable memory ownership.
 *
 * <p>{@link ActorMindStartup} calls this blocking factory on its startup worker. Schema
 * initialization is additive and versioned (character memory, the ingestion cursor table
 * through {@link JdbcIngestionCursorStore}, the spend ledger through {@link JdbcSpendStore}, then
 * character sheets through {@link JdbcPersonaStore}, then the world record through
 * {@link JdbcWorldReset}); village history is installed with character memory and shares
 * the same worker/pool through {@link JdbcVillageHistoryStore}. no old repository, database creation or identity import runs. When
 * Core could be read, {@link JdbcWorldReset#reconcile} then runs with its replacements of the
 * residents' world before durable memory is handed out, so a replacement not yet handled
 * empties the world-bound tables before anything reads them ("Automatic on a
 * new world"). A failed open closes the
 * new pool before propagating failure. Once returned, {@link DurableActorMemory} owns asynchronous
 * repository and pool cleanup, and the {@link SpendStore}, {@link PersonaStore} and
 * {@link JdbcMemorySummary} borrow the same pool without closing it.
 *
 * <p>A single memory worker needs one pooled connection. Acquisition/connect deadlines are
 * ten seconds, socket reads fifteen seconds, SQL statements ten seconds and lock waits five
 * seconds. These bound database stalls without making a timeout proof of transaction rollback.
 */
public final class ActorMemoryDatabase {
    private ActorMemoryDatabase() {
    }

    /**
     * Durable memory and the stores that share its pool.
     *
     * @param memory owns the pool and its single storage worker
     * @param spend reads and saves spend totals; run its calls through {@link DurableActorMemory#runOnStorage}
     *     once memory operations may be in flight
     * @param personas reads and saves character sheets, run the same way
     * @param world what the start found of replacements of the residents' world; empty when Core
     *     could not be read
     * @param summaries counts what one character remembers for an operator's question, run the same way
     */
    public record Storage(DurableActorMemory memory, SpendStore spend, PersonaStore personas,
                          Optional<JdbcWorldReset.Outcome> world, VillageHistoryStore villageHistory,
                          ai.epic.minds.memory.AppointmentStore appointments,
                          ai.epic.minds.runtime.budget.JdbcSmokeAllowance smokeAllowance,
                          ai.epic.minds.memory.AppointmentAuthority appointmentAuthority,
                          ai.epic.minds.memory.PaidTalkOfferStore paidTalkOffers, JdbcMemorySummary summaries) {
    }

    /** Opens durable memory alone, for callers that record no spend. */
    public static DurableActorMemory open(
            ActorMemoryDatabaseSettings database, ActorMindSettings limits) throws SQLException {
        return openStorage(database, limits, JdbcWorldReset.Report.UNREAD).memory();
    }

    /**
     * Opens and validates durable storage; callers must not invoke this on Paper's main thread.
     *
     * @param world what Core reports of replacements of the world the residents live in; unread,
     *     nothing is compared or cleared
     */
    public static Storage openStorage(
            ActorMemoryDatabaseSettings database, ActorMindSettings limits, JdbcWorldReset.Report world)
            throws SQLException {
        HikariConfig config = new HikariConfig();
        config.setPoolName("EpicAIMindsCharacterMemory");
        config.setDriverClassName("org.postgresql.Driver");
        config.setJdbcUrl(database.jdbcUrl());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(10_000);
        config.setValidationTimeout(5_000);
        config.setInitializationFailTimeout(10_000);
        config.setIdleTimeout(60_000);
        config.setMaxLifetime(300_000);
        config.addDataSourceProperty("connectTimeout", "10");
        config.addDataSourceProperty("socketTimeout", "15");
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.addDataSourceProperty("options", "-c statement_timeout=10000 -c lock_timeout=5000");
        HikariDataSource pool = new HikariDataSource(config);
        try {
            JdbcCharacterMemoryRepository repository = new JdbcCharacterMemoryRepository(pool, pool::close);
            repository.initializeSchema();
            JdbcIngestionCursorStore cursors = new JdbcIngestionCursorStore(pool);
            cursors.initializeSchema();
            JdbcSpendStore spend = new JdbcSpendStore(pool);
            spend.initializeSchema();
            JdbcPersonaStore personas = new JdbcPersonaStore(pool);
            personas.initializeSchema();
            JdbcWorldReset worlds = new JdbcWorldReset(pool);
            worlds.initializeSchema();
            // Before durable memory exists, so nothing has read what a new world empties.
            Optional<JdbcWorldReset.Outcome> found = world.read()
                    ? Optional.of(worlds.reconcile(world, Instant.now())) : Optional.empty();
            var appointments = new ai.epic.minds.memory.JdbcAppointmentStore(pool,repository.appointmentAuthority());
            appointments.recover();
            return new Storage(new DurableActorMemory(repository, cursors, limits.maxActors(), limits.entriesPerActor(),
                    limits.maxPendingMemoryOperations(), Clock.systemUTC()), spend, personas, found, new JdbcVillageHistoryStore(pool), appointments, new ai.epic.minds.runtime.budget.JdbcSmokeAllowance(pool), repository.appointmentAuthority(),
                    new ai.epic.minds.memory.JdbcPaidTalkOfferStore(pool), new JdbcMemorySummary(pool));
        } catch (SQLException | RuntimeException failure) {
            pool.close();
            throw failure;
        }
    }
}
