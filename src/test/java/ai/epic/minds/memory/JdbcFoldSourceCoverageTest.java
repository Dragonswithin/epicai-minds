package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real SQL verifies participation evidence and summary are one durable idempotent fact. */
final class JdbcFoldSourceCoverageTest {
    private final UUID actor=UUID.randomUUID(), character=UUID.randomUUID(), player=UUID.randomUUID();
    private final Instant at=Instant.parse("2026-11-17T15:00:00Z");
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;
    @BeforeEach void setup() throws Exception {
        data=new JdbcDataSource();
        data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository=new JdbcCharacterMemoryRepository(data,()->{}); repository.initializeSchema();
    }
    @Test void coverageSurvivesPruningReopenAndExactRetryWhileMembershipChangesConflict() throws Exception {
        UUID first=UUID.randomUUID(), second=UUID.randomUUID(), source=UUID.randomUUID();
        var fold=fold(source,Optional.of(Set.of(first,second)));
        assertEquals(MemoryWriteResult.ACCEPTED,repository.remember(fold,1));
        repository.remember(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,at),"A private conversation.",at,
                Optional.of(player),Optional.of("personal"),true,Optional.empty()),1);
        repository=new JdbcCharacterMemoryRepository(data,()->{}); repository.initializeSchema();
        assertTrue(repository.recall(character,1,Set.of(player)).contains(fold));
        assertEquals(Optional.of(Set.of(first,second)),fold.reading("An own-person reading.").foldedSources());
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(fold(source,Optional.of(new LinkedHashSet<>(List.of(second,first)))),1));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT,repository.remember(fold(source,Optional.of(Set.of(first))),1));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT,repository.remember(fold(source,Optional.empty()),1));
        assertTrue(repository.recall(UUID.randomUUID(),128,Set.of(player)).isEmpty());
    }
    @Test void failedSummaryInsertCannotLeaveReceiptOrCoverageAndSameSourceCanRetry() throws Exception {
        var fold=fold(UUID.randomUUID(),Optional.of(Set.of(UUID.randomUUID())));
        sql("ALTER TABLE epicai_minds_character_memories ADD CONSTRAINT fixture_fail CHECK(folded_sources IS NULL)");
        assertThrows(SQLException.class,()->repository.remember(fold,1));
        assertEquals(0,count("epicai_minds_character_memory_receipts"));
        assertEquals(0,count("epicai_minds_character_memories"));
        sql("ALTER TABLE epicai_minds_character_memories DROP CONSTRAINT fixture_fail");
        assertEquals(MemoryWriteResult.ACCEPTED,repository.remember(fold,1));
        assertTrue(repository.recall(character,1,Set.of(player)).contains(fold));
    }
    @Test void legacySummaryRetainsUnknownCoverageWithoutRewritingItsRetryFingerprint() throws Exception {
        var fold=fold(UUID.randomUUID(),Optional.empty()); repository.remember(fold,1);
        repository.initializeSchema(); repository.initializeSchema();
        var read=repository.recall(character,1,Set.of(player)).getFirst();
        assertTrue(read.foldedSources().isEmpty());
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(fold,1));
    }
    @Test void corruptParticipationFailsTheReadInsteadOfHidingUnprovenRawFacts() throws Exception {
        repository.remember(fold(UUID.randomUUID(),Optional.of(Set.of(UUID.randomUUID()))),1);
        sql("UPDATE epicai_minds_character_memories SET folded_sources='not-a-source'");
        assertThrows(SQLException.class,()->repository.recall(character,128,Set.of(player)));
    }
    @Test void metadataIsBoundedExactAndLegalOnlyForOwnNonconfidentialPublishedFold() throws Exception {
        Set<UUID> maximum=new HashSet<>(); for(int i=0;i<128;i++) maximum.add(UUID.randomUUID());
        var fold=fold(UUID.randomUUID(),Optional.of(maximum)); repository.remember(fold,1);
        assertEquals(maximum,repository.recall(character,1,Set.of(player)).getFirst().foldedSources().orElseThrow());
        maximum.add(UUID.randomUUID()); assertThrows(IllegalArgumentException.class,()->fold(UUID.randomUUID(),Optional.of(maximum)));
        assertThrows(IllegalArgumentException.class,()->fold(UUID.randomUUID(),Optional.of(Set.of())));
        assertThrows(IllegalArgumentException.class,()->new ActorMemoryEntry(actor,character,fold.source(),fold.summary(),at,
                Optional.of(player),Optional.of("other"),false,fold.foldedSources()));
        assertThrows(IllegalArgumentException.class,()->new ActorMemoryEntry(actor,character,fold.source(),fold.summary(),at,
                Optional.of(player),fold.topic(),true,fold.foldedSources()));
        assertThrows(SQLException.class,()->FoldSourceCoverage.decode("00000000-0000-0000-0000-000000000001,00000000-0000-0000-0000-000000000001"));
    }
    private ActorMemoryEntry fold(UUID source,Optional<Set<UUID>> coverage) {
        return new ActorMemoryEntry(actor,character,new ActorMemorySource(source,
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,at),"They grow herbs and mend tools.",at,
                Optional.of(player),Optional.of(ConversationRecollection.ACQUAINTANCE),false,coverage);
    }
    private void sql(String command) throws SQLException {try(var c=data.getConnection();var s=c.createStatement()){s.execute(command);}}
    private long count(String table) throws SQLException {try(var c=data.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM "+table)){assertTrue(r.next());return r.getLong(1);}}
}
