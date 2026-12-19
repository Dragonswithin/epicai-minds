package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ai.epic.minds.runtime.budget.JdbcSpendStore;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link JdbcWorldReset} on H2 in PostgreSQL mode, with every schema of the
 * plugin installed as the plugin installs it: a fresh install with no replacement reported
 * clears and writes nothing; a replacement not yet handled, a missing marker included (the test server's
 * first start after its reset), empties exactly the world-bound tables in one go and writes the
 * marker; one already handled clears nothing; a later one clears again; and the spend ledger and
 * the schema rows are never touched. No installed PostgreSQL, Paper server or provider is
 * reached, and H2 does not prove PostgreSQL's row lock or advisory lock.
 */
final class JdbcWorldResetTest {
    private static final Instant NOW = Instant.parse("2026-11-15T15:00:00Z");
    private static final String OVERWORLD = "minecraft:overworld";
    private static final JdbcWorldReset.Replacement FIRST = new JdbcWorldReset.Replacement(OVERWORLD,
            UUID.fromString("00000000-0000-4000-8000-0000000000a1"),
            Optional.of(UUID.fromString("00000000-0000-4000-8000-0000000000b2")), 2, NOW.minusSeconds(30));
    private static final JdbcWorldReset.Replacement SECOND = new JdbcWorldReset.Replacement(OVERWORLD,
            UUID.fromString("00000000-0000-4000-8000-0000000000b2"),
            Optional.of(UUID.fromString("00000000-0000-4000-8000-0000000000c3")), 3, NOW.plusSeconds(3600));
    private JdbcDataSource dataSource;
    private JdbcWorldReset reset;

    @BeforeEach
    void installEverySchemaAndFillTheTables() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:world_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).initializeSchema();
        new JdbcIngestionCursorStore(dataSource).initializeSchema();
        new JdbcSpendStore(dataSource).initializeSchema();
        new JdbcPersonaStore(dataSource).initializeSchema();
        reset = new JdbcWorldReset(dataSource);
        reset.initializeSchema();
        UUID character = UUID.randomUUID();
        UUID source = UUID.randomUUID();
        new JdbcPaidTalkOfferStore(dataSource).prepare(new PaidTalkOfferStore.Offer(UUID.randomUUID(), UUID.randomUUID(),
                character, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Rowan", 2, NOW, NOW.plusSeconds(30)));
        execute("INSERT INTO epicai_minds_memory_characters (memory_identity, next_commit_order) VALUES ('"
                + character + "', 2)");
        execute("INSERT INTO epicai_minds_character_memory_receipts (memory_identity, source_id, payload_sha256,"
                + " commit_order) VALUES ('" + character + "', '" + source + "', '" + "0".repeat(64) + "', 1)");
        execute("INSERT INTO epicai_minds_character_memories (memory_identity, source_id, actor_id, source_kind,"
                + " source_occurred_epoch_second, source_occurred_nano, summary, committed_epoch_second, committed_nano,"
                + " commit_order, with_player, topic) VALUES ('" + character + "', '" + source + "', '" + UUID.randomUUID()
                + "', 'PUBLISHED_DIALOGUE_SUMMARY', 1, 0, 'I promised to mend a tool.', 1, 0, 1, '" + UUID.randomUUID() + "', 'promise')");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).initializeSchema();
        execute("INSERT INTO epicai_minds_appointments (memory_identity,source_id,actor_id,player_id,place_label,day_time,"
                + "agreed_second,agreed_nano,commit_order,attempts,state) VALUES ('"+character+"','"+UUID.randomUUID()+"','"
                +UUID.randomUUID()+"','"+UUID.randomUUID()+"','home','noon',1,0,1,0,'PENDING')");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).rememberDeal(new PlayerDealRecord(
                UUID.randomUUID(), UUID.randomUUID(), character, UUID.randomUUID(), NOW,
                List.of(new PlayerDealRecord.Item("minecraft:dirt", 1)), List.of(),
                "A player had 1 dirt from me as a gift."), 1);
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).rememberMeeting(
                new PlayerMeeting(UUID.randomUUID(), UUID.randomUUID(), character, UUID.randomUUID(), NOW));
        new JdbcPersonaStore(dataSource).save(character, PersonaSheetTest.MARA, "claude-haiku-5-5", NOW);
        new JdbcVillageHistoryStore(dataSource).archive(source, 1, List.of(new VillageHistoryEvent(source,
                UUID.randomUUID(), UUID.randomUUID(), 1, "village", "NAMED", NOW,
                "{}", true, Optional.empty())), Set.of(VillageHistoryStore.Gap.PRIOR_HISTORY_UNKNOWN));
        execute("INSERT INTO epicai_minds_ingestion_gaps VALUES ('villagers-settled-merchants-v1','"
                + UUID.randomUUID() + "','PRIOR_HISTORY_UNKNOWN',0,0)");
        execute("INSERT INTO epicai_minds_ingestion_cursors (consumer_id, run_id, event_sequence) VALUES ('minds', '"
                + UUID.randomUUID() + "', 7)");
        execute("INSERT INTO epicai_minds_spend_totals (scope_kind, scope_id, period_kind, period_start_epoch_day,"
                + " nano_usd, requests) VALUES ('SERVER', '" + new UUID(0, 0) + "', 'MONTH', 20407, 795775000, 1405)");
    }

    @AfterEach
    void discardIsolatedDatabase() throws SQLException {
        execute("SHUTDOWN");
    }

    @Test void worldResetNeverReplenishesAnExhaustedSmokeRun() throws SQLException {
        var run=UUID.randomUUID();var allowance=new ai.epic.minds.runtime.budget.JdbcSmokeAllowance(dataSource);
        allowance.prepare(run);assertTrue(allowance.reserve(run,UUID.randomUUID()));
        reset.reconcile(report(FIRST),NOW);allowance.prepare(run);
        assertFalse(allowance.reserve(run,UUID.randomUUID()));
        assertFalse(JdbcWorldReset.WORLD_BOUND.contains("epicai_minds_smoke_allowances"));
    }

    @Test
    void aFreshInstallWithNoReplacementReportedClearsAndWritesNothing() throws SQLException {
        JdbcWorldReset.Outcome outcome = reset.reconcile(report(), NOW);

        assertEquals(JdbcWorldReset.Kind.NONE_REPORTED, outcome.kind());
        assertEquals(Map.of(), outcome.cleared());
        assertEquals(everyTableHoldingOneRow(), counts());
        assertEquals(0L, count("epicai_minds_world_replacements_handled"), "no marker is written");
    }

    @Test
    void aFirstStartWithAReplacementPendingEmptiesTheWorldBoundTablesAndLeavesTheLedger() throws SQLException {
        long schemaRows = count("epicai_minds_character_memory_schema");

        JdbcWorldReset.Outcome outcome = reset.reconcile(report(FIRST), NOW);

        assertEquals(JdbcWorldReset.Kind.CLEARED, outcome.kind(), "a missing marker is a replacement not handled");
        assertEquals(List.of(FIRST), outcome.unhandled());
        Map<String, Long> held = new LinkedHashMap<>();
        JdbcWorldReset.WORLD_BOUND.forEach(table -> held.put(table, 1L));
        assertEquals(held, outcome.cleared(), "each table's rows are counted as it is emptied");
        Map<String, Long> after = counts();
        JdbcWorldReset.WORLD_BOUND.forEach(table -> assertEquals(0L, after.get(table), table));
        assertEquals(1L, count("epicai_minds_spend_totals"), "the spend ledger is untouched");
        assertEquals(schemaRows, count("epicai_minds_character_memory_schema"), "schema rows are untouched");
        assertEquals(1L, count("epicai_minds_world_replacements_handled"), "the marker is written");
    }

    @Test
    void aReplacementAlreadyHandledClearsNothing() throws SQLException {
        reset.reconcile(report(FIRST), NOW);
        execute("INSERT INTO epicai_minds_ingestion_cursors (consumer_id, run_id, event_sequence) VALUES ('minds', '"
                + UUID.randomUUID() + "', 3)");

        JdbcWorldReset.Outcome outcome = reset.reconcile(report(FIRST), NOW.plusSeconds(60));

        assertEquals(JdbcWorldReset.Kind.ALREADY_HANDLED, outcome.kind());
        assertEquals(1L, count("epicai_minds_ingestion_cursors"), "what the new world wrote since is kept");
    }

    @Test
    void aLaterReplacementClearsAgain() throws SQLException {
        reset.reconcile(report(FIRST), NOW);
        execute("INSERT INTO epicai_minds_ingestion_cursors (consumer_id, run_id, event_sequence) VALUES ('minds', '"
                + UUID.randomUUID() + "', 3)");

        JdbcWorldReset.Outcome outcome = reset.reconcile(report(FIRST, SECOND), NOW.plusSeconds(7200));

        assertEquals(JdbcWorldReset.Kind.CLEARED, outcome.kind());
        assertEquals(List.of(SECOND), outcome.unhandled(), "only the one not handled");
        assertEquals(0L, count("epicai_minds_ingestion_cursors"));
        assertEquals(JdbcWorldReset.Kind.ALREADY_HANDLED, reset.reconcile(report(FIRST, SECOND), NOW).kind());
    }

    @Test
    void aRealReplacementAfterCoresRecordWasWipedStillClears() throws SQLException {
        reset.reconcile(report(FIRST), NOW);
        execute("INSERT INTO epicai_minds_ingestion_cursors (consumer_id, run_id, event_sequence) VALUES ('minds', '"
                + UUID.randomUUID() + "', 3)");
        // Core's record of generations wiped: its next real replacement starts again at generation 1.
        JdbcWorldReset.Replacement afterWipe = new JdbcWorldReset.Replacement(OVERWORLD, SECOND.previousId(),
                SECOND.currentId(), 1, NOW.plusSeconds(86_400));

        JdbcWorldReset.Outcome outcome = reset.reconcile(report(afterWipe), NOW.plusSeconds(86_400));

        assertEquals(JdbcWorldReset.Kind.CLEARED, outcome.kind(), "a new previous id is a new replacement");
        assertEquals(0L, count("epicai_minds_ingestion_cursors"));
    }

    @Test
    void versionOnesHandledReplacementMovesIntoTheSetAndItsTableGoes() throws SQLException {
        versionOne(FIRST.previousId(), FIRST.generation());

        reset.initializeSchema();

        assertEquals(1L, count("epicai_minds_world_replacements_handled"), "the test server's one row is kept");
        assertEquals(JdbcWorldReset.Kind.ALREADY_HANDLED, reset.reconcile(report(FIRST), NOW).kind(),
                "the reset it records is not cleared again");
        assertEquals(everyTableHoldingOneRow(), counts());
        try (Connection connection = dataSource.getConnection(); ResultSet tables = connection.getMetaData()
                .getTables(null, null, "epicai_minds_world_replacement", null)) {
            assertEquals(false, tables.next(), "version 1's table is dropped");
        }
    }

    /** Puts the database back as version 1 left it: its table holding one handled replacement. */
    private void versionOne(UUID previousId, long generation) throws SQLException {
        execute("DROP TABLE epicai_minds_world_replacements_handled");
        execute("DROP TABLE epicai_minds_world_generation_floor");
        execute("CREATE TABLE epicai_minds_world_replacement (record_key VARCHAR(16) PRIMARY KEY, world_key VARCHAR(128)"
                + " NOT NULL, generation BIGINT NOT NULL, previous_id UUID NOT NULL, current_id UUID, noticed_at TIMESTAMP"
                + " WITH TIME ZONE NOT NULL, handled_at TIMESTAMP WITH TIME ZONE NOT NULL)");
        execute("INSERT INTO epicai_minds_world_replacement VALUES ('residents', '" + OVERWORLD + "', " + generation
                + ", '" + previousId + "', NULL, TIMESTAMP WITH TIME ZONE '2026-11-15 23:06:14+00',"
                + " TIMESTAMP WITH TIME ZONE '2026-11-15 23:08:20+00')");
        execute("UPDATE epicai_minds_character_memory_schema SET schema_version = 1 WHERE schema_id = 'world'");
    }

    @Test
    void versionOnesGenerationCoversEveryEarlierListedReplacementWithoutClearing() throws SQLException {
        JdbcWorldReset.Replacement earlier = new JdbcWorldReset.Replacement(OVERWORLD, UUID.randomUUID(),
                Optional.of(FIRST.previousId()), 1, NOW.minusSeconds(86_400));
        versionOne(FIRST.previousId(), FIRST.generation());

        reset.initializeSchema();
        JdbcWorldReset.Outcome outcome = reset.reconcile(report(earlier, FIRST), NOW);

        assertEquals(JdbcWorldReset.Kind.ALREADY_HANDLED, outcome.kind(),
                "version 1 had handled every replacement up to its generation");
        assertEquals(everyTableHoldingOneRow(), counts(), "nothing is cleared");
        assertEquals(2L, count("epicai_minds_world_replacements_handled"), "both are marked by id");
        assertEquals(0L, count("epicai_minds_world_generation_floor"), "the floor is used once");
        assertEquals(JdbcWorldReset.Kind.CLEARED, reset.reconcile(report(earlier, FIRST, SECOND), NOW).kind(),
                "one above it is a replacement not handled");
    }

    @Test
    void aTableOfTheSameNameInAnotherSchemaIsNotVersionOnes() throws SQLException {
        execute("CREATE SCHEMA other");
        execute("CREATE TABLE other.epicai_minds_world_replacement (world_key VARCHAR(128))");

        reset.initializeSchema();

        assertEquals(JdbcWorldReset.Kind.CLEARED, reset.reconcile(report(FIRST), NOW).kind(),
                "with no version 1 of its own, a pending replacement still clears");
    }

    @Test
    void theReportIsOfTheResidentsWorldAlone() {
        JdbcWorldReset.Replacement nether = new JdbcWorldReset.Replacement("minecraft:the_nether", UUID.randomUUID(),
                Optional.of(UUID.randomUUID()), 9, NOW);

        assertEquals(List.of(FIRST, SECOND),
                JdbcWorldReset.Report.of(OVERWORLD, List.of(FIRST, nether, SECOND)).replacements());
        assertEquals(List.of(), JdbcWorldReset.Report.of(OVERWORLD, List.of(nether)).replacements(),
                "another world's replacement clears nothing here");
    }

    private static JdbcWorldReset.Report report(JdbcWorldReset.Replacement... replacements) {
        return new JdbcWorldReset.Report(true, List.of(replacements));
    }

    private static Map<String, Long> everyTableHoldingOneRow() {
        Map<String, Long> expected = new LinkedHashMap<>();
        JdbcWorldReset.WORLD_BOUND.forEach(table -> expected.put(table, 1L));
        expected.put("epicai_minds_spend_totals", 1L);
        return expected;
    }

    private Map<String, Long> counts() throws SQLException {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : JdbcWorldReset.WORLD_BOUND) {
            counts.put(table, count(table));
        }
        counts.put("epicai_minds_spend_totals", count("epicai_minds_spend_totals"));
        return counts;
    }

    private long count(String table) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
