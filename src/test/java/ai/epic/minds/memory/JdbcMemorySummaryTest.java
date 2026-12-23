package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.CharacterMemorySummary.Counterpart;
import ai.epic.minds.memory.CharacterMemorySummary.Entry;
import ai.epic.minds.memory.CharacterMemorySummary.Kind;
import ai.epic.minds.memory.CharacterMemorySummary.Topic;
import ai.epic.minds.memory.CharacterMemorySummary.Who;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link JdbcMemorySummary} over rows that {@link JdbcCharacterMemoryRepository} wrote: the
 * counts, the kinds of counterpart, the order and paging of the entries, and that the text of a talk
 * comes back when it is asked for and only then.
 *
 * <p>Each test owns one in-memory H2 database in PostgreSQL mode and reads it as a user who may only
 * select, so a summary that wrote anything would fail. H2 checks the SQL's meaning; it does not show
 * that an installed PostgreSQL accepts it.
 */
final class JdbcMemorySummaryTest {
    private static final Instant DAY = Instant.parse("2026-12-01T10:00:00Z");
    private static final int RETAIN = 32;
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID garrick = UUID.randomUUID();
    private final UUID attacker = UUID.randomUUID();
    private final UUID resident = UUID.randomUUID();
    private final UUID hearsay = UUID.randomUUID();
    private final String url = "jdbc:h2:mem:memory_summary_" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE";
    private final JdbcDataSource owner = new JdbcDataSource();
    private final JdbcDataSource reader = new JdbcDataSource();
    private final JdbcMemorySummary summaries = new JdbcMemorySummary(reader);
    private JdbcCharacterMemoryRepository repository;

    @BeforeEach
    void rememberAFewThings() throws SQLException {
        owner.setURL(url + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        reader.setURL(url + ";IFEXISTS=TRUE"); // Joins the open database in its mode; only an admin may name one.
        reader.setUser("reader");
        reader.setPassword("reader");
        repository = new JdbcCharacterMemoryRepository(owner, () -> { });
        repository.initializeSchema();
        execute("CREATE USER reader PASSWORD 'reader'");
        execute("GRANT SELECT ON SCHEMA public TO reader");
    }

    @AfterEach
    void discardDatabase() throws SQLException {
        repository.close();
        execute("SHUTDOWN");
    }

    @Test
    void itCountsTheKindsTheSubjectsAndTheCounterpartsAndWithholdsWhatWasSaid() throws SQLException {
        aLifeWithTalks();

        CharacterMemorySummary read = summaries.read(character, false, 100, 0);

        assertEquals(7, read.total());
        assertEquals(Map.of(Kind.TALK, 5, Kind.DEED, 1, Kind.LIFE, 1), read.kinds());
        assertEquals(Optional.of(at(0)), read.oldest());
        assertEquals(Optional.of(at(6)), read.newest());
        assertEquals(1, read.confidences());
        assertEquals(1, read.playersMet());
        assertEquals(0, read.deals());
        assertEquals(List.of(new Topic(Optional.of("name"), 2, at(6)), new Topic(Optional.empty(), 1, at(0)),
                new Topic(Optional.of("danger"), 1, at(3)), new Topic(Optional.of("personal"), 1, at(2)),
                new Topic(Optional.of("places"), 1, at(5)),
                new Topic(Optional.of(ConversationRecollection.RESIDENT_REGARD), 1, at(4))), read.topics());
        assertEquals(4, read.counterparts());
        assertEquals(List.of(new Counterpart(garrick, Who.PLAYER, 3, at(6)), new Counterpart(hearsay, Who.OTHER, 1, at(5)),
                new Counterpart(resident, Who.RESIDENT, 1, at(4)), new Counterpart(attacker, Who.PLAYER, 1, at(3))),
                read.mostOften());
        assertEquals(List.of(
                new Entry(Kind.TALK, Optional.of("name"), true, Optional.of(garrick), false, at(6), Optional.empty()),
                new Entry(Kind.TALK, Optional.of(ConversationRecollection.RESIDENT_REGARD), true, Optional.of(resident),
                        false, at(4), Optional.of("liked")),
                new Entry(Kind.TALK, Optional.of("places"), false, Optional.of(hearsay), false, at(5), Optional.empty()),
                new Entry(Kind.DEED, Optional.of("danger"), false, Optional.of(attacker), false, at(3),
                        Optional.of("A player attacked me.")),
                new Entry(Kind.TALK, Optional.of("personal"), false, Optional.of(garrick), true, at(2), Optional.empty()),
                new Entry(Kind.TALK, Optional.of("name"), false, Optional.of(garrick), false, at(1), Optional.empty()),
                new Entry(Kind.LIFE, Optional.empty(), false, Optional.empty(), false, at(0),
                        Optional.of("I gave Martha 2 sweet berries."))), read.page(),
                "the lasting ones first, the newest name among them, then the newest");
        for (String words : List.of("Garrick", "Gary", "gold", "Old Tom")) {
            assertFalse(read.toString().contains(words), words);
        }
    }

    @Test
    void theTextOfATalkComesWhenItIsAskedForAndNothingElseDiffers() throws SQLException {
        aLifeWithTalks();
        CharacterMemorySummary withheld = summaries.read(character, false, 100, 0);

        CharacterMemorySummary shown = summaries.read(character, true, 100, 0);

        assertEquals(List.of("Gary", "liked", "Old Tom has left for the coast.", "A player attacked me.",
                "Garrick told me he buried gold under the mill.", "Garrick", "I gave Martha 2 sweet berries."),
                shown.page().stream().map(entry -> entry.text().orElseThrow()).toList());
        List<Entry> silenced = new ArrayList<>();
        for (int index = 0; index < withheld.page().size(); index++) {
            Entry entry = shown.page().get(index);
            Optional<String> text = withheld.page().get(index).text();
            assertTrue(text.isEmpty() || text.equals(entry.text()), "what is shown to everybody reads the same");
            silenced.add(new Entry(entry.kind(), entry.topic(), entry.lasting(), entry.with(), entry.confidential(),
                    entry.happenedAt(), text));
        }
        assertEquals(withheld, new CharacterMemorySummary(shown.characterId(), shown.total(), shown.kinds(), shown.oldest(),
                shown.newest(), shown.confidences(), shown.playersMet(), shown.deals(), shown.topics(), shown.counterparts(),
                shown.mostOften(), silenced));
        assertEquals(shown.page().subList(2, 4), summaries.read(character, true, 2, 2).page(), "a page of it too");
    }

    @Test
    void theUserTheseTestsReadAsMayNotWrite() throws SQLException {
        try (Connection connection = reader.getConnection(); Statement statement = connection.createStatement()) {
            assertThrows(SQLException.class, () -> statement.execute("DELETE FROM epicai_minds_character_memories"));
        }
    }

    @Test
    void whatStandsUnderARegardAndIsNoneIsWithheldLikeATalk() throws SQLException {
        said("He said my bread is the worst in the land.", 1, garrick, ConversationRecollection.REGARD, false);

        assertEquals(Optional.empty(), summaries.read(character, false, 1, 0).page().getFirst().text());
        assertEquals(Optional.of("He said my bread is the worst in the land."),
                summaries.read(character, true, 1, 0).page().getFirst().text());
    }

    @Test
    void thePagesShowEveryEntryOnceAndTheCountsStayThoseOfTheWhole() throws SQLException {
        said("Garrick", 0, garrick, "name", false);
        for (int index = 1; index < 6; index++) {
            event("I gave Martha " + index + " sweet berries.", index, null, null);
        }

        List<Entry> whole = summaries.read(character, false, JdbcMemorySummary.MOST_ENTRIES, 0).page();
        assertEquals(6, whole.size());
        assertTrue(whole.getFirst().lasting());
        assertEquals(whole.subList(0, 4), summaries.read(character, false, 4, 0).page());
        assertEquals(whole.subList(4, 6), summaries.read(character, false, 4, 4).page());
        assertEquals(6, summaries.read(character, false, 4, 4).total());
        assertEquals(List.of(), summaries.read(character, false, 4, 6).page());
    }

    @Test
    void aDealIsCountedAndItsPlayerIsKnownAsOne() throws SQLException {
        repository.rememberDeal(new PlayerDealRecord(UUID.randomUUID(), actor, character, garrick, at(1),
                List.of(new PlayerDealRecord.Item("minecraft:dirt", 13)), List.of(new PlayerDealRecord.Item("minecraft:emerald", 1)),
                "A player bought 13 dirt from me for 1 emerald."), RETAIN);

        assertEquals(1, summaries.read(character, false, 10, 0).deals());
    }

    @Test
    void aCharacterNothingIsStoredOfReadsAsEmpty() throws SQLException {
        event("I ate bread.", 0, null, null);

        CharacterMemorySummary read = summaries.read(UUID.randomUUID(), false, 25, 0);

        assertEquals(0, read.total());
        assertEquals(Map.of(Kind.TALK, 0, Kind.DEED, 0, Kind.LIFE, 0), read.kinds());
        assertTrue(read.oldest().isEmpty() && read.newest().isEmpty());
        assertTrue(read.topics().isEmpty() && read.mostOften().isEmpty() && read.page().isEmpty());
    }

    @Test
    void aPageOutsideItsBoundsIsRefusedAndADatabaseThatIsGoneIsNoEmptyMemory() throws SQLException {
        for (int[] page : new int[][] {{0, 0}, {JdbcMemorySummary.MOST_ENTRIES + 1, 0}, {1, -1}}) {
            assertThrows(IllegalArgumentException.class, () -> summaries.read(character, false, page[0], page[1]));
        }
        execute("SHUTDOWN");

        assertThrows(SQLException.class, () -> summaries.read(character, false, 1, 0));
    }

    /** Seven entries of every kind, five of them said in talks with a player, a resident and about somebody else. */
    private void aLifeWithTalks() throws SQLException {
        event("I gave Martha 2 sweet berries.", 0, null, null);
        said("Garrick", 1, garrick, "name", false);
        said("Garrick told me he buried gold under the mill.", 2, garrick, "personal", true);
        event("A player attacked me.", 3, attacker, "danger");
        said("liked", 4, resident, ConversationRecollection.RESIDENT_REGARD, false);
        repository.remember(new ActorMemoryEntry(actor, resident, source(ActorMemorySource.Kind.OBSERVED_EVENT, 0),
                "I ate bread.", at(0)), RETAIN); // Makes the counterpart a character with a memory of its own.
        said("Old Tom has left for the coast.", 5, hearsay, "places", false);
        said("Gary", 6, garrick, "name", false);
        repository.rememberMeeting(new PlayerMeeting(UUID.randomUUID(), actor, character, garrick, at(1)));
    }

    private void said(String text, int minute, UUID with, String topic, boolean confidential) throws SQLException {
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(new ActorMemoryEntry(actor, character,
                source(ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, minute), text, at(minute), Optional.of(with),
                Optional.of(topic), confidential, Optional.empty()), RETAIN));
    }

    private void event(String text, int minute, UUID with, String topic) throws SQLException {
        assertEquals(MemoryWriteResult.ACCEPTED, repository.remember(new ActorMemoryEntry(actor, character,
                source(ActorMemorySource.Kind.OBSERVED_EVENT, minute), text, at(minute), Optional.ofNullable(with),
                Optional.ofNullable(topic), false, Optional.empty()), RETAIN));
    }

    private static ActorMemorySource source(ActorMemorySource.Kind kind, int minute) {
        return new ActorMemorySource(UUID.randomUUID(), kind, at(minute));
    }

    private static Instant at(int minute) {
        return DAY.plusSeconds(60L * minute);
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = owner.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
