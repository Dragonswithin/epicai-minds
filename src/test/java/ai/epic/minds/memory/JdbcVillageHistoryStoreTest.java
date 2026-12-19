package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Actual SQL confirms archive/projection separation, immutable receipts, corruption and transaction rollback. */
final class JdbcVillageHistoryStoreTest {
    private final UUID source = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private JdbcDataSource data;
    private JdbcVillageHistoryStore store;

    @BeforeEach void setup() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(data, () -> { }).initializeSchema();
        store = new JdbcVillageHistoryStore(data);
    }

    @Test void acceptedFactsSurviveReopenAndProjectionWithoutProseRetentionOrCurrentRoster() throws SQLException {
        var first = event(1, true);
        store.archive(source, 2, List.of(first, event(2, true)), Set.of(VillageHistoryStore.Gap.PRIOR_HISTORY_UNKNOWN));
        store = new JdbcVillageHistoryStore(data);
        store.archive(source, 1, List.of(first), Set.of());
        assertEquals(2, store.pending(16).size());
        store.projected(first);
        assertEquals(1, store.pending(16).size());
        assertEquals(first, store.history(world, "village", 2).getLast());
        assertEquals(1, count("epicai_minds_village_history_gaps"));
        assertTrue(store.history(UUID.randomUUID(), "village", 16).isEmpty());
        assertTrue(store.history(world, "other", 16).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> store.history(world, "village", 129));
    }

    @Test void changedIdAtSamePositionAndChangedPayloadAreConflictsNotDuplicates() throws SQLException {
        var first = event(1, true);
        store.archive(source, 1, List.of(first), Set.of());
        assertThrows(SQLException.class, () -> store.archive(source, 1, List.of(event(1, true)), Set.of()));
        var changed = new VillageHistoryEvent(source, first.eventId(), world, 1, "village", "NAMED", Instant.EPOCH,
                "{\"name\":\"changed\"}", true, Optional.empty());
        assertThrows(SQLException.class, () -> store.archive(source, 1, List.of(changed), Set.of()));
        assertEquals(List.of(first), store.pending(16));
    }

    @Test void lateGapInsertFailureRollsBackWholePageThenSameFactsRetryExactly() throws SQLException {
        sql("ALTER TABLE epicai_minds_village_history_gaps ADD CONSTRAINT fail_gap CHECK(through_sequence < 0)");
        var first = event(1, true);
        assertThrows(SQLException.class, () -> store.archive(source, 1, List.of(first),
                Set.of(VillageHistoryStore.Gap.APPEND_UNCONFIRMED)));
        assertEquals(0, count("epicai_minds_village_history"));
        sql("ALTER TABLE epicai_minds_village_history_gaps DROP CONSTRAINT fail_gap");
        store.archive(source, 1, List.of(first), Set.of(VillageHistoryStore.Gap.APPEND_UNCONFIRMED));
        store.archive(source, 1, List.of(first), Set.of(VillageHistoryStore.Gap.APPEND_UNCONFIRMED));
        assertEquals(1, count("epicai_minds_village_history"));
        assertEquals(1, count("epicai_minds_village_history_gaps"));
    }

    @Test void unknownMembershipIsRetainedNotAcknowledgedAsEmptyAndCannotBeSilentlyReplaced() throws SQLException {
        var unknown = event(1, false);
        store.archive(source, 1, List.of(unknown), Set.of());
        assertFalse(store.pending(1).getFirst().projectionKnown());
        assertThrows(IllegalArgumentException.class, () -> store.projected(unknown));
        assertThrows(SQLException.class, () -> store.projected(event(2, true)));
        assertEquals(1, store.pending(1).size());
    }

    @Test void corruptionOrIndexMismatchCannotBecomeAnEmptySuccessfulHistoryRead() throws SQLException {
        var first = event(1, true);
        store.archive(source, 1, List.of(first), Set.of());
        sql("UPDATE epicai_minds_village_history SET payload='{}'");
        assertThrows(SQLException.class, () -> store.pending(16));
        assertThrows(SQLException.class, () -> store.archive(source, 1, List.of(first), Set.of()));
    }

    @Test void historicalRecipientAndUnknownVsEmptySurviveExplicitCodec() {
        var member = new VillageHistoryEvent.Member(UUID.randomUUID(), UUID.randomUUID());
        var memory = new VillageHistoryEvent.Projection("ALARM_RAISED", Optional.empty(), Optional.empty(),
                Optional.empty(), true, List.of(member));
        var event = new VillageHistoryEvent(source, UUID.randomUUID(), world, 1, "village", "ALARM_RAISED",
                Instant.ofEpochSecond(6, 9), "{\"raid\":true}", true, Optional.of(memory));
        assertEquals(event, VillageHistoryCodec.decode(VillageHistoryCodec.encode(event)));
        assertEquals(event(1, false).projectionKnown(), false);
        assertThrows(IllegalArgumentException.class, () -> new VillageHistoryEvent.Projection("HOSTILE_KILLED",
                Optional.empty(), Optional.empty(), Optional.empty(), false, List.of()));
    }

    @Test void acceptedSourceCannotBeReplacedEvenAfterProjectionAndLostCursor() throws SQLException {
        var first = event(1, true);
        store.archive(source, 1, List.of(first), Set.of()); store.projected(first);
        UUID replacement = UUID.randomUUID();
        var event = new VillageHistoryEvent(replacement, UUID.randomUUID(), world, 1, "village", "NAMED",
                Instant.EPOCH, "{}", true, Optional.empty());
        assertThrows(SQLException.class, () -> store.archive(replacement, 1, List.of(event), Set.of()));
        assertEquals(List.of(first), store.history(world, "village", 16));
    }

    private VillageHistoryEvent event(long sequence, boolean known) {
        return new VillageHistoryEvent(source, UUID.randomUUID(), world, sequence, "village", "NAMED", Instant.EPOCH,
                "{\"name\":\"A village\"}", known, Optional.empty());
    }
    private void sql(String sql) throws SQLException {
        try (var c = data.getConnection(); var s = c.createStatement()) { s.execute(sql); }
    }
    private long count(String table) throws SQLException {
        try (var c = data.getConnection(); var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertTrue(r.next()); return r.getLong(1);
        }
    }
}
