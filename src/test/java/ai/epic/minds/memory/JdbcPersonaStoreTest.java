package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the character sheet SQL and its schema beside character memory, offline on H2.
 *
 * <p>Each test owns one uniquely named in-memory H2 database in PostgreSQL mode. No installed
 * PostgreSQL database, Paper server or provider is accessed, and H2 does not prove PostgreSQL's
 * advisory lock or transactional DDL.
 */
final class JdbcPersonaStoreTest {
    private static final Instant WRITTEN = Instant.parse("2026-11-10T08:00:00Z");
    private final UUID character = UUID.randomUUID();
    private JdbcDataSource dataSource;
    private JdbcPersonaStore store;

    @BeforeEach
    void createIsolatedDatabase() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:personas_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcCharacterMemoryRepository(dataSource, () -> { }).initializeSchema();
        store = new JdbcPersonaStore(dataSource);
        store.initializeSchema();
    }

    @AfterEach
    void discardIsolatedDatabase() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void aSheetIsWrittenOnceAndReadBackByAnotherStoreOnTheSameDatabase() throws SQLException {
        assertEquals(Optional.empty(), store.load(character));

        assertTrue(store.save(character, PersonaSheetTest.MARA, "claude-haiku-5-5", WRITTEN));

        JdbcPersonaStore restarted = new JdbcPersonaStore(dataSource);
        restarted.initializeSchema();
        assertEquals(Optional.of(PersonaSheetTest.MARA), restarted.load(character));
        assertEquals(Optional.empty(), restarted.load(UUID.randomUUID()), "a replacement character has none");
    }

    @Test
    void aSecondSheetForTheSameCharacterIsNotStoredAndTheFirstStands() throws SQLException {
        store.save(character, PersonaSheetTest.MARA, "claude-haiku-5-5", WRITTEN);
        PersonaSheet other = new PersonaSheet("Quick and loud.", List.of("ale"), List.of("rain"), "Wolves.",
                "A horse.", "Dull.", "Fools.", "Came from the east.");

        assertFalse(store.save(character, other, "claude-haiku-5-5", WRITTEN.plusSeconds(60)));

        assertEquals(Optional.of(PersonaSheetTest.MARA), store.load(character));
    }

    @Test
    void theNewestSheetsAreReadNewestFirstAndARowThatIsNotASheetIsLeftToItsOwnRead() throws SQLException {
        UUID older = UUID.randomUUID();
        UUID broken = UUID.randomUUID();
        store.save(older, PersonaSheetTest.MARA, "claude-haiku-5-5", WRITTEN);
        store.save(character, PersonaSheetTest.MARA, "claude-haiku-5-5", WRITTEN.plusSeconds(60));
        try (Connection connection = dataSource.getConnection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO epicai_minds_personas (character_id, sheet, model, written_at) VALUES (?, ?, ?, ?)")) {
            insert.setObject(1, broken);
            insert.setString(2, "{\"speech\":\"only this\"}");
            insert.setString(3, "claude-haiku-5-5");
            insert.setTimestamp(4, java.sql.Timestamp.from(WRITTEN.plusSeconds(120)));
            insert.executeUpdate();
        }

        assertEquals(List.of(character, older), List.copyOf(store.newest(10).keySet()));
        assertEquals(List.of(character), List.copyOf(store.newest(2).keySet()), "the limit counts rows, broken or not");
        assertThrows(SQLException.class, () -> store.load(broken));
    }

    @Test
    void aStoredRowThatIsNotASheetIsAFailureNotAnAbsentSheet() throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO epicai_minds_personas (character_id, sheet, model, written_at) VALUES (?, ?, ?, ?)")) {
            insert.setObject(1, character);
            insert.setString(2, "{\"speech\":\"only this\"}");
            insert.setString(3, "claude-haiku-5-5");
            insert.setTimestamp(4, java.sql.Timestamp.from(WRITTEN));
            insert.executeUpdate();
        }

        assertThrows(SQLException.class, () -> store.load(character));
        assertFalse(store.save(character, PersonaSheetTest.MARA, "claude-haiku-5-5", WRITTEN),
                "it is not written over either");
    }
}
