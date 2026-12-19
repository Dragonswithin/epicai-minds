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

/** Real SQL: exact verbal promises survive prose pruning, never become physical delivery/debt or cross players. */
final class JdbcPromiseRetentionTest {
    private final UUID character = UUID.randomUUID(), actor = UUID.randomUUID(), player = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-11-17T14:40:00Z");
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach void setup() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository = new JdbcCharacterMemoryRepository(data, () -> { }); repository.initializeSchema();
    }

    @Test void openPromiseSurvivesOrdinaryMemoryPruningAndRepositoryReopen() throws Exception {
        var promise = promise(0, true); repository.remember(promise, 2);
        talk(1, 8);
        repository = new JdbcCharacterMemoryRepository(data, () -> { }); repository.initializeSchema();
        var read = repository.recall(character, 1, Set.of(player));
        assertTrue(read.contains(promise), "seven-day promise outlives disposable talk");
        assertTrue(read.stream().filter(promise::equals).findFirst().orElseThrow().confidential());
        assertFalse(repository.recall(UUID.randomUUID(), 128, Set.of(player)).contains(promise));
        assertFalse(repository.recall(character, 1, Set.of(UUID.randomUUID())).contains(promise));
        var rebound = new ActorMemoryEntry(UUID.randomUUID(), character, promise.source(), promise.summary(),
                promise.committedAt(), promise.counterpart(), promise.topic(), promise.confidential(), java.util.Optional.empty());
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(rebound, 2));
        assertEquals(actor, read.stream().filter(promise::equals).findFirst().orElseThrow().actorId());
    }

    @Test void exactClosingReceiptStillClosesAfterSettlingTextPrunesAndOtherOpenPromiseSurvives() throws Exception {
        var first = promise(0, false); var other = promise(1, false);
        repository.remember(first, 2); repository.remember(other, 2); talk(2, 8);
        var close = closing(first, player, 10, ConversationRecollection.PROMISE_SETTLED);
        repository.remember(close, 2); talk(11, 20);
        var read = repository.recall(character, 1, Set.of(player));
        assertFalse(read.contains(first)); assertTrue(read.contains(other)); assertFalse(read.contains(close));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(first, 2));
        assertFalse(repository.recall(character, 1, Set.of(player)).contains(first));
    }

    @Test void archiveInsertFailureRollsBackMemoryReceiptAndOrderThenSameSourceRetries() throws Exception {
        sql("ALTER TABLE epicai_minds_promise_history ADD CONSTRAINT fail_fixture CHECK(commit_order < 0)");
        var promise = promise(0, false);
        assertThrows(SQLException.class, () -> repository.remember(promise, 2));
        assertEquals(0, count("epicai_minds_promise_history")); assertEquals(0, count("epicai_minds_character_memory_receipts"));
        assertEquals(0, count("epicai_minds_character_memories"));
        sql("ALTER TABLE epicai_minds_promise_history DROP CONSTRAINT fail_fixture");
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(promise, 2));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(promise, 2));
        assertEquals(1, count("epicai_minds_promise_history"));
    }

    @Test void reservedClosingSourceCannotBeUsedByAnotherPlayerOrOrdinaryTopic() throws Exception {
        var promise = promise(0, false); repository.remember(promise, 2);
        assertThrows(SQLException.class, () -> repository.remember(closing(promise, UUID.randomUUID(), 1,
                ConversationRecollection.PROMISE_SETTLED), 2));
        assertThrows(SQLException.class, () -> repository.remember(closing(promise, player, 1, "talk"), 2));
        assertTrue(repository.recall(character, 1, Set.of(player)).contains(promise));
        assertEquals(1, count("epicai_minds_character_memory_receipts"));
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(closing(promise, player, 2,
                ConversationRecollection.PROMISE_SETTLED), 2));
    }

    @Test void activeOpenRecallIsBoundedAndExpiredArchiveCannotBeResurrectedByRetry() throws Exception {
        var first = promise(0, false); var second = promise(1, false); var third = promise(2, false);
        for (var entry : List.of(first, second, third)) repository.remember(entry, 1);
        var open = repository.recall(character, 1, Set.of(player));
        assertFalse(open.contains(first)); assertTrue(open.contains(second)); assertTrue(open.contains(third));
        repository.remember(entry(player, now.plus(ConversationRecollection.PROMISE_OPEN_FOR), "talk", "The week passed.", false), 1);
        assertEquals(3, count("epicai_minds_promise_history"), "boundary is inclusive");
        repository.remember(entry(player, now.plus(ConversationRecollection.PROMISE_OPEN_FOR).plusSeconds(3),
                "talk", "Another moment passed.", false), 1);
        assertEquals(0, count("epicai_minds_promise_history"));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(first, 1));
        assertEquals(0, count("epicai_minds_promise_history"));
    }

    @Test void startupCopiesOnlyActuallyRetainedLegacyPromisesWithoutDuplicatingOrReopeningClosedOnes() throws Exception {
        var promise = promise(0, false); repository.remember(promise, 32);
        repository.remember(closing(promise, player, 1, ConversationRecollection.PROMISE_SETTLED), 32);
        sql("DELETE FROM epicai_minds_promise_history");
        repository.initializeSchema(); repository.initializeSchema();
        assertEquals(1, count("epicai_minds_promise_history"));
        assertFalse(repository.recall(character, 1, Set.of(player)).contains(promise));
    }

    @Test void wholePersonForgettingAlsoDeletesArchivedPromiseAndExactRetryCannotResurrectIt() throws Exception {
        var promise=promise(0,false); repository.remember(promise,1);
        for(int i=1;i<=64;i++) repository.remember(entry(UUID.randomUUID(),now.plusSeconds(i),"talk",
                "Another traveller spoke.",false),1);
        assertEquals(0,count("epicai_minds_promise_history"),"forgotten whole includes typed promise prose");
        assertFalse(repository.recall(character,128,Set.of(player)).contains(promise));
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(promise,1));
        assertEquals(0,count("epicai_minds_promise_history"));
    }

    @Test void failedArchiveForgettingRollsBackTheNewEntryAndWholePersonDeletionTogether() throws Exception {
        var promise=promise(0,false); repository.remember(promise,1);
        for(int i=1;i<64;i++) repository.remember(entry(UUID.randomUUID(),now.plusSeconds(i),"talk",
                "Another traveller spoke.",false),1);
        sql("CREATE TABLE fixture_promise_guard (memory_identity UUID,source_id UUID,"
                +"FOREIGN KEY(memory_identity,source_id) REFERENCES epicai_minds_promise_history(memory_identity,source_id))");
        sql("INSERT INTO fixture_promise_guard VALUES ('"+character+"','"+promise.source().sourceId()+"')");
        var next=entry(UUID.randomUUID(),now.plusSeconds(64),"talk","One more traveller spoke.",false);
        assertThrows(SQLException.class,()->repository.remember(next,1));
        assertTrue(repository.recall(character,128,Set.of(player)).contains(promise));
        assertEquals(64,count("epicai_minds_character_memory_receipts"));
        sql("DROP TABLE fixture_promise_guard");
        assertEquals(MemoryWriteResult.ACCEPTED,repository.remember(next,1));
        assertEquals(0,count("epicai_minds_promise_history"));
    }

    private ActorMemoryEntry promise(long second, boolean secret) {
        return entry(player, now.plusSeconds(second), ConversationMemory.PROMISE, "They promised to bring wool " + second + ".", secret);
    }
    private ActorMemoryEntry closing(ActorMemoryEntry promise, UUID who, long second, String topic) {
        var at = now.plusSeconds(second);
        return new ActorMemoryEntry(actor, character, new ActorMemorySource(
                ConversationRecollection.settledPromiseSourceId(promise.source().sourceId()),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, at), "That verbal promise was reported kept.", at,
                Optional.of(who), Optional.of(topic), promise.confidential(), java.util.Optional.empty());
    }
    private ActorMemoryEntry entry(UUID who, Instant at, String topic, String text, boolean secret) {
        return new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, at), text, at, Optional.of(who), Optional.of(topic), secret, java.util.Optional.empty());
    }
    private void talk(int from, int to) throws SQLException {
        for (int i=from;i<to;i++) repository.remember(entry(player, now.plusSeconds(i), "talk", "An ordinary conversation " + i, false), 2);
    }
    private void sql(String sql) throws SQLException {
        try(var c=data.getConnection();var s=c.createStatement()){s.execute(sql);}
    }
    private long count(String table) throws SQLException {
        try(var c=data.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM "+table)) {
            assertTrue(r.next()); return r.getLong(1);
        }
    }
}
