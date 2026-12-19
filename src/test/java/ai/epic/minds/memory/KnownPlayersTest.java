package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Recognition completeness must not be inferred from the ordinary bounded prompt recall page. */
final class KnownPlayersTest {
    private final UUID character = UUID.randomUUID();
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
    void repeatedAliasesCannotHideOtherKnownPlayersBehindTheOrdinaryNamePage() throws SQLException {
        Set<UUID> expected = new HashSet<>();
        for (int i = 0; i < CharacterMemoryRepository.PEOPLE; i++) {
            UUID player = UUID.randomUUID();
            expected.add(player);
            name(character, player, "Person" + (char) ('A' + i / 26) + (char) ('A' + i % 26));
        }
        for (UUID player : expected.stream().limit(2).toList()) {
            for (int alias = 0; alias < 127; alias++) {
                name(character, player, "Alias");
            }
        }
        long ordinaryNames = repository.recall(character, 1, Set.of()).stream()
                .filter(entry -> entry.topic().filter("name"::equals).isPresent()).count();
        assertTrue(ordinaryNames < expected.size(), "ordinary name prefetch is not a completeness certificate");
        assertEquals(Optional.of(expected), repository.knownPlayerEvidence(character));
        assertThrows(UnsupportedOperationException.class, () -> repository.knownPlayerEvidence(character).orElseThrow().clear());
    }

    @Test
    void onlyCurrentIncarnationValidatedNameMemoryCountsAndEmptyIsKnownEmpty() throws SQLException {
        UUID named = UUID.randomUUID();
        name(character, named, "Aster");
        name(UUID.randomUUID(), UUID.randomUUID(), "Other");
        repository.remember(entry(character, UUID.randomUUID(), "A player visited.", "visit",
                ActorMemorySource.Kind.OBSERVED_EVENT), 128);
        assertEquals(Optional.of(Set.of(named)), repository.knownPlayerEvidence(character));
        assertEquals(Optional.of(Set.of()), repository.knownPlayerEvidence(UUID.randomUUID()));
        name(character, named, "???");
        assertEquals(Optional.empty(), repository.knownPlayerEvidence(character), "invalid latest name is unknown, not stranger");
    }

    @Test
    void overCapacityImportedEvidenceReturnsUnknownInsteadOfATruncatedSet() throws SQLException {
        for (int i = 0; i < 64; i++) {
            repository.remember(entry(character, UUID.randomUUID(), "Someone", "visit",
                    ActorMemorySource.Kind.OBSERVED_EVENT), 128);
        }
        name(character, UUID.randomUUID(), "Aster");
        // Simulate an older/imported schema with 65 valid name counterpart rows beyond current retention.
        try (var connection = data.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE epicai_minds_character_memories SET topic='name',"
                    + " source_kind='PUBLISHED_DIALOGUE_SUMMARY' WHERE topic='visit'");
        }
        assertEquals(Optional.empty(), repository.knownPlayerEvidence(character));
    }

    private void name(UUID identity, UUID player, String name) throws SQLException {
        repository.remember(entry(identity, player, name, "name", ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY), 128);
    }

    private ActorMemoryEntry entry(UUID identity, UUID player, String text, String topic, ActorMemorySource.Kind kind) {
        return new ActorMemoryEntry(actor, identity, new ActorMemorySource(UUID.randomUUID(), kind, Instant.EPOCH),
                text, Instant.EPOCH, Optional.of(player), Optional.of(topic), false, java.util.Optional.empty());
    }
}
