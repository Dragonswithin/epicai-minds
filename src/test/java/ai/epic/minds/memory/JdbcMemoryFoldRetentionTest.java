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

/** Real SQL: consolidated private knowledge must outlive unrelated prose without immortalizing a person. */
final class JdbcMemoryFoldRetentionTest {
    private final UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID();
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach void setup() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository = new JdbcCharacterMemoryRepository(data, () -> { }); repository.initializeSchema();
    }

    @Test void newestFoldSurvivesUnfoldableTalkRetentionAndReopenAndIsRecalledUnderSmallPromptLimit() throws SQLException {
        var fold = entry(player, "acquaintance", false, "They grow herbs and mend their neighbours' tools.", 1);
        repository.remember(fold, 32);
        for (int i = 2; i < 40; i++) repository.remember(entry(player, "secret", true, "A private new confidence " + i, i), 32);
        repository = new JdbcCharacterMemoryRepository(data, () -> { });
        assertTrue(repository.recall(character, 1, Set.of(player)).contains(fold), "accepted knowledge is not ordinary disposable prose");
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(fold, 32), "source identity remains exact");
        assertFalse(repository.recall(UUID.randomUUID(), 128, Set.of(player)).contains(fold), "replacement characters inherit no fold");
    }

    @Test void retentionKeepsOnlyNewestFoldBeyondTheOrdinaryBound() throws SQLException {
        var older = entry(player, "acquaintance", false, "They tend herbs.", 1);
        var newer = entry(player, "acquaintance", false, "They tend herbs and repair tools.", 2);
        repository.remember(older, 1); repository.remember(newer, 1);
        repository.remember(entry(player, "secret", true, "A new private confidence.", 3), 1);
        var read = repository.recall(character, 1, Set.of(player));
        assertTrue(read.contains(newer)); assertFalse(read.contains(older));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(older, 1));
    }

    @Test void wholePersonForgettingStillRemovesAnOldFoldAndReceiptsStayIdempotent() throws SQLException {
        var fold = entry(player, "acquaintance", false, "They tend herbs.", 1); repository.remember(fold, 1);
        for (int i = 2; i <= 66; i++) repository.remember(entry(UUID.randomUUID(), "talk", false, "A traveller passed by " + i, i), 1);
        assertFalse(repository.recall(character, 128, Set.of(player)).contains(fold));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(fold, 1));
    }

    private ActorMemoryEntry entry(UUID counterpart, String topic, boolean secret, String text, long second) {
        Instant at = Instant.ofEpochSecond(second);
        return new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, at), text, at, Optional.of(counterpart), Optional.of(topic), secret, java.util.Optional.empty());
    }
}
