package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises character memory SQL, restart continuity, receipts, and transaction isolation offline.
 *
 * <p>One test shows that a character's memories are bounded and recalled by kind, so that what
 * its body lived through never pushes out what was said to it or what a player did to it. Four
 * more show that within a kind they are kept by the one they are of: another's talk makes no
 * room among them, the newest name and opinion of somebody outlive their later talk, a character
 * forgets whole the person past the number it keeps, and a talk reads what is kept of the one it
 * is with and under the names that one gave. Each
 * test owns one uniquely named, in-memory H2 database in PostgreSQL mode and closes it
 * afterward. No installed PostgreSQL database, Paper server, script, or model is accessed.
 * Concurrent tests use separate repository connections and bounded waits, never timing sleeps.
 * H2 checks the SQL contract but does not establish PostgreSQL's transactional DDL behavior.
 */
final class JdbcCharacterMemoryRepositoryTest {
    private final UUID actorId = UUID.randomUUID();
    private final UUID memoryIdentity = UUID.randomUUID();
    private JdbcDataSource dataSource;
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach
    void createIsolatedDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:character_memory_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        repository = repository();
        repository.initializeSchema();
    }

    @AfterEach
    void discardIsolatedDatabase() throws SQLException {
        repository.close();
        execute("SHUTDOWN");
    }

    @Test
    void restartPreservesCharacterIdentityProvenanceAndNanosecondTimestamps() throws SQLException {
        ActorMemoryEntry entry = entry("Remembered an observed arrival.");
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(entry, 8));
        repository.close();

        try (JdbcCharacterMemoryRepository restarted = repository()) {
            restarted.initializeSchema();
            List<ActorMemoryEntry> recalled = restarted.recall(memoryIdentity, 8, Set.of());
            assertEquals(List.of(entry), recalled);
            assertThrows(UnsupportedOperationException.class, recalled::clear);
            assertEquals(MemoryWriteResult.DUPLICATE, restarted.remember(recalled.getFirst(), 8));
        }
    }

    @Test
    void retryAfterActorReassociationPreservesOriginalActorAndCommitTime() throws SQLException {
        ActorMemoryEntry first = entry("Remembered a visitor.");
        repository.remember(first, 8);
        ActorMemoryEntry retry = new ActorMemoryEntry(UUID.randomUUID(), memoryIdentity,
                first.source(), first.summary(), first.committedAt().plusSeconds(30));

        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(retry, 8));
        assertEquals(List.of(first), repository.recall(memoryIdentity, 8, Set.of()));
        assertEquals(2, count("SELECT next_commit_order FROM epicai_minds_memory_characters"));
    }

    @Test
    void separateCharactersCanUseTheSameActorAndSourceWithoutSharingMemory() throws SQLException {
        ActorMemoryEntry predecessor = entry("Predecessor's history.");
        UUID successorIdentity = UUID.randomUUID();
        ActorMemoryEntry successor = new ActorMemoryEntry(actorId, successorIdentity,
                predecessor.source(), "Successor's history.", predecessor.committedAt());

        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(predecessor, 8));
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(successor, 8));
        assertEquals(List.of(predecessor), repository.recall(memoryIdentity, 8, Set.of()));
        assertEquals(List.of(successor), repository.recall(successorIdentity, 8, Set.of()));
        assertTrue(repository.recall(UUID.randomUUID(), 8, Set.of()).isEmpty());
    }

    @Test
    void eachKindOfMemoryIsBoundedAndRecalledApartSoEventsNeverPushOutWhatWasSaid() throws SQLException {
        UUID player = UUID.randomUUID();
        ActorMemoryEntry name = said("Garrick", player, "name");
        ActorMemoryEntry told = said("Garrick told me he is a mapmaker.", player, "personal");
        ActorMemoryEntry blow = deed("A player attacked me.", player);
        repository.remember(name, 2);
        repository.remember(told, 2);
        repository.remember(blow, 2);
        List<ActorMemoryEntry> life = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            life.add(entry("I gave Martha " + index + " sweet berries."));
            repository.remember(life.getLast(), 2);
        }

        assertEquals(List.of(life.get(4), life.get(3), blow, told, name), repository.recall(memoryIdentity, 2, Set.of()),
                "five events of its own life pruned only each other, and recall is newest first across the kinds");
        assertEquals(List.of(life.get(4), blow, told, name), repository.recall(memoryIdentity, 1, Set.of()),
                "the newest of each kind, and what it knows people as");

        ActorMemoryEntry later = said("Garrick asked after the well.", player, "places");
        ActorMemoryEntry trade = deed("A player gave me 3 emerald.", player);
        ActorMemoryEntry again = deed("I gave a player 1 spruce log and got 1 emerald in return.", player);
        repository.remember(later, 2);
        repository.remember(trade, 2);
        repository.remember(again, 2);

        assertEquals(List.of(again, trade, later, life.get(4), life.get(3), told, name),
                repository.recall(memoryIdentity, 2, Set.of()),
                "talk pushes out only older talk and a deed only an older deed, and the name outlives the talk after it");
        assertEquals(7, count("SELECT COUNT(*) FROM epicai_minds_character_memories"),
                "the first blow made room for the two deeds after it, and nothing else of this player went");
    }

    @Test
    void whatIsKeptOfOnePersonIsNeverPushedOutByWhatAnotherSaid() throws SQLException {
        UUID garrick = UUID.randomUUID();
        UUID ana = UUID.randomUUID();
        ActorMemoryEntry name = said("Garrick", garrick, "name");
        ActorMemoryEntry mare = said("Garrick keeps a grey mare at the ford.", garrick, "animals");
        repository.remember(name, 2);
        repository.remember(mare, 2);
        List<ActorMemoryEntry> chatter = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            chatter.add(said("Ana spoke of the weather, time " + index + ".", ana, "weather"));
            repository.remember(chatter.getLast(), 2);
        }

        assertEquals(List.of(chatter.get(5), chatter.get(4), name), repository.recall(memoryIdentity, 2, Set.of()),
                "the newest talk is Ana's; of Garrick only the name comes back unasked");
        assertEquals(List.of(chatter.get(5), chatter.get(4), mare, name),
                repository.recall(memoryIdentity, 2, Set.of(garrick)),
                "asked after, what it keeps of Garrick is read however much Ana has said since");
        assertEquals(4, count("SELECT COUNT(*) FROM epicai_minds_character_memories"),
                "Ana's six made room among themselves, two kept");
    }

    @Test
    void theNewestNameAndOpinionOfSomeoneOutliveTheirLaterTalkAndAnOlderNameDoesNot() throws SQLException {
        UUID player = UUID.randomUUID();
        ActorMemoryEntry first = said("Garrick", player, "name");
        ActorMemoryEntry opinion = said("Garrick deals fairly and I like him.", player, "opinion");
        repository.remember(first, 2);
        repository.remember(opinion, 2);
        List<ActorMemoryEntry> talk = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            talk.add(said("Garrick told me thing " + index + ".", player, "other"));
            repository.remember(talk.getLast(), 2);
        }

        assertEquals(List.of(talk.get(3), talk.get(2), opinion, first), repository.recall(memoryIdentity, 8, Set.of(player)),
                "two things said are kept, and beside them what it knows him as and thinks of him");

        ActorMemoryEntry second = said("Aldous", player, "name");
        ActorMemoryEntry changed = said("Aldous lied to me about his name.", player, "opinion");
        repository.remember(second, 2);
        repository.remember(changed, 2);

        assertEquals(List.of(changed, second), repository.recall(memoryIdentity, 8, Set.of(player)),
                "the newest two are the new name and view; the old name and view are ordinary old entries now");
    }

    @Test
    void aCharacterKeepsAFixedNumberOfPeopleAndForgetsWholeTheOneLastHeardOfLongestAgo() throws SQLException {
        UUID firstMet = UUID.randomUUID();
        repository.remember(said("Garrick", firstMet, "name"), 4);
        repository.remember(said("Garrick told me he is a mapmaker.", firstMet, "personal"), 4);
        ActorMemoryEntry blow = deed("A player attacked me.", firstMet);
        repository.remember(blow, 4);
        UUID secondMet = UUID.randomUUID();
        ActorMemoryEntry kept = said("A traveller asked the way to the well.", secondMet, "places");
        repository.remember(kept, 4);
        for (int person = 2; person < CharacterMemoryRepository.PEOPLE; person++) {
            repository.remember(said("A traveller passed through.", UUID.randomUUID(), "other"), 4);
        }
        assertEquals(CharacterMemoryRepository.PEOPLE + 2, count("SELECT COUNT(*) FROM epicai_minds_character_memories"),
                "as many people as it keeps, the first of them with a name and a deed as well");

        repository.remember(said("One traveller too many.", UUID.randomUUID(), "other"), 4);

        assertEquals(List.of(blow), repository.recall(memoryIdentity, 4, Set.of(firstMet)).stream()
                        .filter(entry -> entry.counterpart().filter(firstMet::equals).isPresent()).toList(),
                "all that was said by the one last heard of longest ago is gone, name included; what he did is another kind");
        assertTrue(repository.recall(memoryIdentity, 4, Set.of(secondMet)).contains(kept));
        assertEquals(CharacterMemoryRepository.PEOPLE + 1, count("SELECT COUNT(*) FROM epicai_minds_character_memories"));
    }

    @Test
    void aTalkReadsWhatIsKeptUnderTheNamesTheOneItIsWithGaveAndEveryonesName() throws SQLException {
        UUID garrick = UUID.randomUUID();
        UUID ana = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID asGarrick = NameKey.id("Garrick").orElseThrow();
        ActorMemoryEntry heard = said("Ana says Garrick waters his ale.", asGarrick, "repute");
        ActorMemoryEntry older = said("Sir Garrick of Quillhaven", garrick, "name");
        ActorMemoryEntry newer = said("Aldous", garrick, "name");
        ActorMemoryEntry ofAldous = said("Bob says Aldous is a cheat.", NameKey.id("Aldous").orElseThrow(), "repute");
        ActorMemoryEntry anasName = said("Ana of the mill", ana, "name");
        ActorMemoryEntry blow = deed("A player attacked me.", garrick);
        for (ActorMemoryEntry entry : List.of(heard, older, ofAldous, newer, anasName, blow)) {
            repository.remember(entry, 8);
        }
        List<ActorMemoryEntry> chatter = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            chatter.add(said("Bob spoke of the harvest, time " + index + ".", bob, "farming"));
            repository.remember(chatter.getLast(), 8);
            chatter.add(deed("A player gave me " + (index + 1) + " emerald.", bob));
            repository.remember(chatter.getLast(), 8);
        }

        assertEquals(List.of(chatter.get(5), chatter.get(4), chatter.get(3), chatter.get(2), anasName, newer),
                repository.recall(memoryIdentity, 2, Set.of()),
                "unasked: the newest of each kind and the newest name of each person");
        assertEquals(List.of(chatter.get(5), chatter.get(4), chatter.get(3), chatter.get(2), blow, anasName, newer,
                        ofAldous, older, heard),
                repository.recall(memoryIdentity, 2, Set.of(garrick)),
                "with him: what he did, both names he gave, and what it was told of whoever goes by either");
        assertEquals(repository.recall(memoryIdentity, 2, Set.of(garrick)),
                repository.recall(memoryIdentity, 2, Set.of(garrick, asGarrick)), "an entry found twice comes back once");
        assertTrue(repository.recall(memoryIdentity, 0, Set.of(garrick)).isEmpty());
    }

    @Test
    void askedAfterByNameWhatIsKeptOfWhoeverGoesByItIsReadHoweverOld() throws SQLException {
        UUID garrick = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID asGarrick = NameKey.id("Garrick").orElseThrow();
        ActorMemoryEntry name = said("Garrick of Quillhaven", garrick, "name");
        ActorMemoryEntry mare = said("Garrick keeps a grey mare at the ford.", garrick, "animals");
        ActorMemoryEntry blow = deed("A player attacked me.", garrick);
        ActorMemoryEntry heard = said("Ana says Garrick waters his ale.", asGarrick, "repute");
        for (ActorMemoryEntry entry : List.of(name, mare, blow, heard)) {
            repository.remember(entry, 8);
        }
        List<ActorMemoryEntry> chatter = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            chatter.add(said("Bob spoke of the harvest, time " + index + ".", bob, "farming"));
            repository.remember(chatter.getLast(), 8);
            chatter.add(deed("A player gave me " + (index + 1) + " emerald.", bob));
            repository.remember(chatter.getLast(), 8);
        }

        assertEquals(List.of(chatter.get(5), chatter.get(4), chatter.get(3), chatter.get(2), name),
                repository.recall(memoryIdentity, 2, Set.of(bob)).stream()
                        .filter(entry -> entry != chatter.get(1) && entry != chatter.get(0)).toList(),
                "with Bob and nobody named: of Garrick only the name it knows him by");
        assertEquals(List.of(chatter.get(5), chatter.get(4), chatter.get(3), chatter.get(2), heard, blow, mare, name),
                repository.recall(memoryIdentity, 2, Set.of(bob, asGarrick, NameKey.id("harvest").orElseThrow())),
                "a line that names Garrick has what it keeps of him read, and what it was told of that name");

        // Only a few people are read for a name: one common word cannot pull in a crowd.
        List<UUID> williams = new ArrayList<>();
        for (int index = 0; index < CharacterMemoryRepository.NAMED_FOLLOWED + 2; index++) {
            williams.add(UUID.randomUUID());
            repository.remember(said("Will", williams.getLast(), "name"), 8);
            repository.remember(said("Will number " + index + " mends nets.", williams.getLast(), "work"), 8);
        }
        for (int index = 0; index < 4; index++) {
            repository.remember(said("Bob spoke again, time " + index + ".", bob, "farming"), 8);
        }
        long readForTheName = repository.recall(memoryIdentity, 2, Set.of(bob, NameKey.id("will").orElseThrow())).stream()
                .filter(entry -> entry.summary().endsWith("mends nets.")).count();
        assertEquals(CharacterMemoryRepository.NAMED_FOLLOWED, readForTheName, "the most lately named of them");
    }

    @Test
    void sourceReceiptsSurvivePruningWithoutRestoringEvictedText() throws SQLException {
        ActorMemoryEntry oldest = entry("Old summary should be pruned.");
        ActorMemoryEntry newest = entry("New summary stays available.");
        repository.remember(oldest, 1);
        repository.remember(newest, 1);

        assertEquals(List.of(newest), repository.recall(memoryIdentity, 8, Set.of()));
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(oldest, 1));
        ActorMemoryEntry conflicting = new ActorMemoryEntry(actorId, memoryIdentity,
                oldest.source(), "A changed account of the old source.", oldest.committedAt());
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.remember(conflicting, 1));
        assertEquals(List.of(newest), repository.recall(memoryIdentity, 8, Set.of()));
        assertEquals(2, count("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts"));
        assertEquals(1, count("SELECT COUNT(*) FROM epicai_minds_character_memories"));
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM epicai_minds_character_memory_receipts")) {
            assertEquals(4, rows.getMetaData().getColumnCount());
            while (rows.next()) {
                assertTrue(rows.getString("payload_sha256").matches("[0-9a-f]{64}"));
            }
        }
    }

    @Test
    void changedKindOrOccurrenceTimeConflictsWithoutChangingExistingEvidence() throws SQLException {
        ActorMemoryEntry original = entry("Original summary.");
        repository.remember(original, 8);
        ActorMemorySource changedKind = new ActorMemorySource(original.source().sourceId(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, original.source().occurredAt());
        ActorMemorySource changedTime = new ActorMemorySource(original.source().sourceId(),
                original.source().kind(), original.source().occurredAt().plusNanos(1));

        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.remember(
                new ActorMemoryEntry(actorId, memoryIdentity, changedKind, original.summary(), Instant.EPOCH), 8));
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.remember(
                new ActorMemoryEntry(actorId, memoryIdentity, changedTime, original.summary(), Instant.EPOCH), 8));
        assertEquals(List.of(original), repository.recall(memoryIdentity, 8, Set.of()));
    }

    @Test
    void retentionUsesSerializedCommitOrderEvenWhenCallerClocksGoBackwards() throws SQLException {
        ActorMemoryEntry first = entry("First commit.");
        ActorMemoryEntry second = new ActorMemoryEntry(actorId, memoryIdentity,
                source(), "Second commit.", Instant.EPOCH);
        ActorMemoryEntry third = new ActorMemoryEntry(actorId, memoryIdentity,
                source(), "Third commit.", Instant.EPOCH.minusSeconds(100));
        repository.remember(first, 2);
        repository.remember(second, 2);
        repository.remember(first, 2);
        repository.remember(third, 2);

        assertEquals(List.of(third, second), repository.recall(memoryIdentity, 8, Set.of()));
        assertEquals(List.of(third), repository.recall(memoryIdentity, 1, Set.of()));
        assertTrue(repository.recall(memoryIdentity, 0, Set.of()).isEmpty());
    }

    @Test
    void failedEntryInsertRollsBackReceiptAndCharacterOrdering() throws SQLException {
        execute("ALTER TABLE epicai_minds_character_memories"
                + " ADD CONSTRAINT reject_test_summary CHECK (summary <> 'Rejected summary.')");
        ActorMemoryEntry rejected = entry("Rejected summary.");

        assertThrows(SQLException.class, () -> repository.remember(rejected, 8));
        assertEquals(0, count("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts"));
        assertEquals(0, count("SELECT COUNT(*) FROM epicai_minds_memory_characters"));
        ActorMemoryEntry corrected = new ActorMemoryEntry(actorId, memoryIdentity,
                rejected.source(), "Accepted summary.", rejected.committedAt());
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(corrected, 8));
        assertEquals(1, count("SELECT commit_order FROM epicai_minds_character_memory_receipts"));
    }

    @Test
    void independentRepositoriesSerializeFirstWriteAndRetainBothSourceReceipts() throws Exception {
        try (JdbcCharacterMemoryRepository another = repository();
             var workers = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            ActorMemoryEntry first = entry("First concurrent summary.");
            ActorMemoryEntry second = entry("Second concurrent summary.");
            Future<MemoryWriteResult> left = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return repository.remember(first, 1);
            });
            Future<MemoryWriteResult> right = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return another.remember(second, 1);
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            assertEquals(MemoryWriteResult.ACCEPTED, left.get(15, TimeUnit.SECONDS));
            assertEquals(MemoryWriteResult.ACCEPTED, right.get(15, TimeUnit.SECONDS));
            assertEquals(2, count("SELECT COUNT(*) FROM epicai_minds_character_memory_receipts"));
            assertEquals(1, count("SELECT COUNT(*) FROM epicai_minds_character_memories"));
            assertEquals(3, count("SELECT next_commit_order FROM epicai_minds_memory_characters"));
            assertEquals(2, count("SELECT commit_order FROM epicai_minds_character_memories"));
        }
    }

    @Test
    void concurrentIdenticalSourceIsAcceptedExactlyOnce() throws Exception {
        try (JdbcCharacterMemoryRepository another = repository();
             var workers = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            ActorMemoryEntry entry = entry("Same source from two callers.");
            Future<MemoryWriteResult> left = workers.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return repository.remember(entry, 8);
            });
            Future<MemoryWriteResult> right = workers.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                return another.remember(entry, 8);
            });
            start.countDown();

            assertEquals(Set.of(MemoryWriteResult.ACCEPTED, MemoryWriteResult.DUPLICATE),
                    Set.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS)));
            assertEquals(List.of(entry), repository.recall(memoryIdentity, 8, Set.of()));
        }
    }

    @Test
    void schemaInitializationIsAdditiveAndRejectsUnsupportedVersions() throws SQLException {
        execute("CREATE TABLE npc_player_memories (legacy_marker VARCHAR(30) NOT NULL)");
        execute("INSERT INTO npc_player_memories VALUES ('untouched')");
        repository.initializeSchema();

        assertEquals(1, count("SELECT COUNT(*) FROM npc_player_memories WHERE legacy_marker = 'untouched'"));
        execute("UPDATE epicai_minds_character_memory_schema SET schema_version = 4");
        assertThrows(SQLException.class, repository::initializeSchema);
        assertEquals(4, count("SELECT schema_version FROM epicai_minds_character_memory_schema"));
    }

    @Test
    void aVersionOneDatabaseIsMigratedAndItsRowsReadAsOfNoPlayerTopicOrConfidence() throws SQLException {
        JdbcDataSource old = new JdbcDataSource();
        old.setURL("jdbc:h2:mem:character_memory_v1_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = old.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : JdbcTransactions.readScript("/memory/character-memory-v1.sql").split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
            UUID source = UUID.randomUUID();
            statement.execute("INSERT INTO epicai_minds_memory_characters VALUES ('" + memoryIdentity + "', 2)");
            statement.execute("INSERT INTO epicai_minds_character_memory_receipts VALUES ('" + memoryIdentity + "', '"
                    + source + "', '" + "a".repeat(64) + "', 1)");
            statement.execute("INSERT INTO epicai_minds_character_memories (memory_identity, source_id, actor_id,"
                    + " source_kind, source_occurred_epoch_second, source_occurred_nano, summary,"
                    + " committed_epoch_second, committed_nano, commit_order) VALUES ('" + memoryIdentity + "', '"
                    + source + "', '" + actorId + "', 'OBSERVED_EVENT', 1, 0, 'An old memory.', 2, 0, 1)");

            JdbcCharacterMemoryRepository migrated = new JdbcCharacterMemoryRepository(old, () -> { });
            migrated.initializeSchema();
            migrated.initializeSchema();

            ActorMemoryEntry kept = migrated.recall(memoryIdentity, 1, Set.of()).getFirst();
            assertEquals("An old memory.", kept.summary());
            assertEquals(Optional.empty(), kept.counterpart());
            assertEquals(Optional.empty(), kept.topic());
            assertFalse(kept.confidential());
            try (ResultSet version = statement.executeQuery("SELECT schema_version FROM"
                    + " epicai_minds_character_memory_schema WHERE schema_id = 'character-memory'")) {
                assertTrue(version.next());
                assertEquals(3, version.getInt(1));
            }
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void aConversationMemoryKeepsWhoItWasWithItsTopicAndWhetherItIsAConfidence() throws SQLException {
        UUID player = UUID.randomUUID();
        ActorMemoryEntry secret = new ActorMemoryEntry(actorId, memoryIdentity, source(),
                "Sam told me where he hid his diamonds.", Instant.parse("2026-11-10T08:00:00Z"), Optional.of(player),
                Optional.of("personal"), true, java.util.Optional.empty());

        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(secret, 8));

        assertEquals(secret, repository.recall(memoryIdentity, 1, Set.of()).getFirst());
        ActorMemoryEntry noLongerSecret = new ActorMemoryEntry(actorId, memoryIdentity, secret.source(),
                secret.summary(), secret.committedAt(), Optional.of(player), Optional.of("personal"), false, java.util.Optional.empty());
        assertEquals(MemoryWriteResult.SOURCE_CONFLICT, repository.remember(noLongerSecret, 8),
                "whether it is a confidence is part of what was recorded");
        assertEquals(MemoryWriteResult.DUPLICATE, repository.remember(secret, 8));
        assertThrows(IllegalArgumentException.class, () -> new ActorMemoryEntry(actorId, memoryIdentity, source(),
                "x", Instant.EPOCH, Optional.empty(), Optional.of("Not A Word"), false, java.util.Optional.empty()));
    }

    @Test
    void closedRepositoryRejectsAllAccessAndClosesDataSourceOnce() throws SQLException {
        AtomicInteger closures = new AtomicInteger();
        JdbcCharacterMemoryRepository owned = new JdbcCharacterMemoryRepository(dataSource, closures::incrementAndGet);
        owned.close();
        owned.close();

        assertEquals(1, closures.get());
        assertThrows(SQLException.class, owned::initializeSchema);
        assertThrows(SQLException.class, () -> owned.remember(entry("Late summary."), 8));
        assertThrows(SQLException.class, () -> owned.recall(memoryIdentity, 8, Set.of()));
        assertThrows(SQLException.class, () -> owned.recall(memoryIdentity, 0, Set.of()));
    }

    @Test
    void limitsFailBeforeAnyWrite() throws SQLException {
        ActorMemoryEntry entry = entry("Valid summary.");
        assertThrows(IllegalArgumentException.class, () -> repository.remember(entry, 0));
        assertThrows(IllegalArgumentException.class, () -> repository.remember(entry, 129));
        assertThrows(IllegalArgumentException.class, () -> repository.recall(memoryIdentity, -1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> repository.recall(memoryIdentity, 129, Set.of()));
        assertThrows(NullPointerException.class, () -> repository.recall(null, 1, Set.of()));
        assertThrows(NullPointerException.class, () -> repository.recall(memoryIdentity, 1, null));
        Set<UUID> tooMany = java.util.stream.Stream.generate(UUID::randomUUID)
                .limit(CharacterMemoryRepository.MAX_WITH + 1).collect(java.util.stream.Collectors.toSet());
        assertThrows(IllegalArgumentException.class, () -> repository.recall(memoryIdentity, 1, tooMany),
                "more than a talk may ask after");
        assertEquals(0, count("SELECT COUNT(*) FROM epicai_minds_memory_characters"));
        assertFalse(repository.recall(memoryIdentity, 1, Set.of()).iterator().hasNext());
    }

    private JdbcCharacterMemoryRepository repository() {
        return new JdbcCharacterMemoryRepository(dataSource, () -> { });
    }

    private ActorMemoryEntry entry(String summary) {
        return new ActorMemoryEntry(actorId, memoryIdentity, source(), summary,
                Instant.parse("2026-10-12T12:00:00.987654321Z"));
    }

    /** A memory of a conversation with this player, as the memory writer stores one. */
    private ActorMemoryEntry said(String summary, UUID player, String topic) {
        return new ActorMemoryEntry(actorId, memoryIdentity, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, Instant.parse("2026-10-12T11:00:00.123456789Z")),
                summary, Instant.parse("2026-10-12T12:00:00.987654321Z"), Optional.of(player), Optional.of(topic), false, java.util.Optional.empty());
    }

    /** A memory of what this player did, as event ingestion stores one. */
    private ActorMemoryEntry deed(String summary, UUID player) {
        return new ActorMemoryEntry(actorId, memoryIdentity, source(), summary,
                Instant.parse("2026-10-12T12:00:00.987654321Z"), Optional.of(player), Optional.of("danger"), false, java.util.Optional.empty());
    }

    private static ActorMemorySource source() {
        return new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT,
                Instant.parse("2026-10-12T11:00:00.123456789Z"));
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery(sql)) {
            assertTrue(row.next());
            return row.getLong(1);
        }
    }
}
