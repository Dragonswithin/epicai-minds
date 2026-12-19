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

/** Actual SQL boundaries: exact physical transaction identity, pruning, failure and incarnation isolation. */
final class JdbcPlayerDealsTest {
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach
    void setup() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
    }

    @Test
    void exactTransactionsStayDistinctAndReboundRetriesStayDuplicatesAfterPruningAndRestart() throws SQLException {
        PlayerDealRecord first = deal(UUID.randomUUID(), 13);
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(first, 1));
        PlayerDealRecord second = deal(UUID.randomUUID(), 13);
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(second, 1));
        repository.close();
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
        PlayerDealRecord rebound = new PlayerDealRecord(first.transactionId(), UUID.randomUUID(), character, player,
                first.completedAt(), first.gave(), first.got(), "A player traded with me.");
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(rebound, 1));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.rememberDeal(deal(first.transactionId(), 14), 1));
        assertEquals(List.of(second.asMemory()), repository.recall(character, 1, Set.of(player)));
        assertTrue(repository.recall(UUID.randomUUID(), 128, Set.of(player)).isEmpty());
    }

    @Test
    void prosePruningCannotLoseDealsAndAmountsAndCounterpartRemainExact() throws SQLException {
        PlayerDealRecord deal = deal(UUID.randomUUID(), 13);
        repository.rememberDeal(deal, 2);
        for (int i = 0; i < 5; i++) {
            repository.remember(new ActorMemoryEntry(actor, character,
                    new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, Instant.EPOCH),
                    "A player visited.", Instant.EPOCH, Optional.of(player), Optional.of("visit"), false, java.util.Optional.empty()), 1);
        }
        var recalled = repository.recall(character, 1, Set.of(player));
        assertTrue(recalled.contains(deal.asMemory()));
        assertEquals(Optional.of(player), deal.asMemory().counterpart());
        assertFalse(deal.asMemory().confidential());
        try (var connection = data.getConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT gave, got FROM epicai_minds_player_deals")) {
            assertTrue(rows.next());
            assertEquals("minecraft:dirt=13", rows.getString(1));
            assertEquals("minecraft:emerald=1", rows.getString(2));
        }
    }

    @Test
    void failedFactInsertRollsBackReceiptAndOrderThenExactRetryCanSucceed() throws SQLException {
        try (var connection = data.getConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE epicai_minds_player_deals ADD CONSTRAINT fail_fixture CHECK (commit_order < 0)");
        }
        PlayerDealRecord deal = deal(UUID.randomUUID(), 13);
        assertThrows(SQLException.class, () -> repository.rememberDeal(deal, 2));
        try (var connection = data.getConnection(); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM epicai_minds_player_deal_receipts")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            statement.execute("ALTER TABLE epicai_minds_player_deals DROP CONSTRAINT fail_fixture");
        }
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(deal, 2));
    }

    @Test
    void aPartlyAcceptedGiftIsRecapturedOnceForItsOriginalCharacterAndUnnamedGiver() throws SQLException {
        UUID operation = UUID.randomUUID();
        Instant close = Instant.parse("2026-11-18T12:00:00Z");
        var bread = new PlayerDealRecord.Item("minecraft:bread", 2);
        var apples = new PlayerDealRecord.Item("minecraft:apple", 1);
        assertTrue(PlayerDealRecord.receivedGift(operation, actor, character, player, close, List.of()).isEmpty());
        var gift = PlayerDealRecord.receivedGift(operation, actor, character, player, close,
                List.of(bread, apples, bread)).orElseThrow();
        assertEquals("A player gave me 1 apple, 4 bread.", gift.summary());
        assertEquals(List.of(), gift.gave());
        assertEquals(List.of(apples, new PlayerDealRecord.Item("minecraft:bread", 4)), gift.got());
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(gift, 4));
        repository.close();
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        repository.initializeSchema();
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(PlayerDealRecord.receivedGift(operation,
                actor, character, player, close, List.of(apples, bread, bread)).orElseThrow(), 4));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.rememberDeal(PlayerDealRecord.receivedGift(operation,
                actor, character, player, close, List.of(bread)).orElseThrow(), 4));
        assertEquals(List.of(gift.asMemory()), repository.recall(character, 4, Set.of(player)));
        assertTrue(repository.recall(UUID.randomUUID(), 4, Set.of(player)).isEmpty());
    }

    @Test
    void enrichesOnlyAnExistingMatchingGiftFromAnOriginalReceipt() throws SQLException {
        var operation = UUID.randomUUID();
        var close = Instant.parse("2026-11-18T12:00:00Z");
        var items = List.of(new PlayerDealRecord.Item("minecraft:bread", 2));
        var generic = PlayerDealRecord.receivedGift(operation, actor, character, player, close, items).orElseThrow();
        var ground = PlayerDealRecord.receivedGift(operation, actor, character, player, close, items,
                PlayerDealRecord.GiftHandover.AGREED_GROUND_PICKUP).orElseThrow();
        var window = PlayerDealRecord.receivedGift(operation, actor, character, player, close, items,
                PlayerDealRecord.GiftHandover.WINDOW_CLOSE).orElseThrow();
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(generic, 1));
        assertEquals(List.of(generic.asMemory()), repository.recall(character, 1, Set.of(player)));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(ground, 1));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.rememberDeal(window, 1));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(generic, 1));
        assertEquals(List.of(ground.asMemory()), repository.recall(character, 1, Set.of(player)));

        var newer = deal(UUID.randomUUID(), 9);
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(newer, 1));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(ground, 1));
        assertEquals(List.of(newer.asMemory()), repository.recall(character, 1, Set.of(player)));
    }

    @Test
    void informedStoreReceiptEnrichesEitherDeliveryOrderWithoutRevivingPrunedOrConflictingTransactions() throws SQLException {
        var first = deal(UUID.randomUUID(), 9);
        var storeFirst = deal(UUID.randomUUID(), 7).fromVillageStore();
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(first, 2));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.rememberDeal(deal(first.transactionId(), 8).fromVillageStore(), 2));
        assertEquals(List.of(first.asMemory()), repository.recall(character, 2, Set.of(player)));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(first.fromVillageStore(), 2));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(first, 2));
        assertEquals(List.of(first.fromVillageStore().asMemory()), repository.recall(character, 2, Set.of(player)));
        assertEquals(MemoryWriteResult.ACCEPTED, repository.rememberDeal(storeFirst, 1));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(deal(storeFirst.transactionId(), 7), 1));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.rememberDeal(first.fromVillageStore(), 1));
        assertEquals(List.of(storeFirst.asMemory()), repository.recall(character, 2, Set.of(player)));
    }

    @Test
    void worldResetEmptiesFactsAndOpaqueReceiptsTogether() throws SQLException {
        repository.rememberDeal(deal(UUID.randomUUID(), 13), 2);
        JdbcWorldReset reset = new JdbcWorldReset(data);
        reset.initializeSchema();
        // The complete startup owns these other tables; their real owners install them here, so a
        // table the reset gains later cannot be missing from this fixture.
        new JdbcPersonaStore(data).initializeSchema();
        new JdbcIngestionCursorStore(data).initializeSchema();
        var report = new JdbcWorldReset.Report(true, List.of(new JdbcWorldReset.Replacement("minecraft:overworld",
                UUID.randomUUID(), Optional.of(UUID.randomUUID()), 1, Instant.EPOCH)));
        var result = reset.reconcile(report, Instant.EPOCH);
        assertEquals(1L, result.cleared().get("epicai_minds_player_deals"));
        assertEquals(1L, result.cleared().get("epicai_minds_player_deal_receipts"));
        assertTrue(repository.recall(character, 1, Set.of(player)).isEmpty());
    }

    private PlayerDealRecord deal(UUID transaction, int amount) {
        return new PlayerDealRecord(transaction, actor, character, player, Instant.parse("2026-11-16T12:00:00.123456789Z"),
                List.of(new PlayerDealRecord.Item("minecraft:dirt", amount)),
                List.of(new PlayerDealRecord.Item("minecraft:emerald", 1)),
                "A player bought " + amount + " dirt from me for 1 emerald.");
    }
}
