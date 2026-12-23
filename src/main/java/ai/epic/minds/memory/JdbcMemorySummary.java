package ai.epic.minds.memory;

import ai.epic.minds.memory.CharacterMemorySummary.Counterpart;
import ai.epic.minds.memory.CharacterMemorySummary.Entry;
import ai.epic.minds.memory.CharacterMemorySummary.Kind;
import ai.epic.minds.memory.CharacterMemorySummary.Topic;
import ai.epic.minds.memory.CharacterMemorySummary.Who;
import ai.epic.minds.memory.ConversationRecollection.Regard;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * Counts and dates what one character remembers, for an operator's question; it only selects.
 *
 * <p>It borrows the character-memory pool, which {@link JdbcCharacterMemoryRepository} initializes
 * and closes, and separates the kinds and the entries that outlive pruning by that class's own
 * conditions, so a summary cannot sort an entry otherwise than the store keeps it. Every read
 * blocks on JDBC: run it through {@link DurableActorMemory#runOnStorage}, whose single worker is
 * also the only writer, so the counts and the page of one answer agree.
 *
 * <p>The text of what was said in a talk is selected only when the caller asks for it, because it can
 * hold a player's own words; see {@link CharacterMemorySummary}. Otherwise it never leaves the
 * database. A line that code wrote from an event is always shown, and so is a regard, which is one
 * word of {@link Regard}; anything else stored under that topic counts as said in a talk.
 */
public final class JdbcMemorySummary {
    /** Most entries one page holds. */
    public static final int MOST_ENTRIES = 100;
    /** Most counterparts named, those with most entries first. */
    public static final int MOST_COUNTERPARTS = 20;
    private static final String MEMORIES = " FROM epicai_minds_character_memories WHERE memory_identity = ?";
    private static final String COUNT_KIND = "SELECT COUNT(*) AS entries, MIN(source_occurred_epoch_second) AS oldest,"
            + " MAX(source_occurred_epoch_second) AS newest,"
            + " SUM(CASE WHEN confidential THEN 1 ELSE 0 END) AS confidences" + MEMORIES + " AND ";
    private static final String COUNT_TOPICS = "SELECT COALESCE(topic, '') AS about, COUNT(*) AS entries,"
            + " MAX(source_occurred_epoch_second) AS newest" + MEMORIES
            + " GROUP BY COALESCE(topic, '') ORDER BY entries DESC, about";
    /** Topics that only a player's own entries carry. */
    private static final String OF_PLAYERS = "('" + ConversationRecollection.NAME + "', '" + ConversationRecollection.REGARD
            + "', '" + ConversationRecollection.ACQUAINTANCE + "')";
    private static final String COUNT_PEOPLE = """
            SELECT m.with_player AS somebody, COUNT(*) AS entries, MAX(m.source_occurred_epoch_second) AS newest,
                   SUM(CASE WHEN m.source_kind = 'OBSERVED_EVENT' OR m.topic IN %s THEN 1 ELSE 0 END) AS as_player,
                   (SELECT COUNT(*) FROM epicai_minds_player_meetings p
                    WHERE p.memory_identity = ? AND p.player_id = m.with_player) AS met,
                   (SELECT COUNT(*) FROM epicai_minds_memory_characters c
                    WHERE c.memory_identity = m.with_player) AS characters
            FROM epicai_minds_character_memories m
            WHERE m.memory_identity = ? AND m.with_player IS NOT NULL
            GROUP BY m.with_player ORDER BY entries DESC, newest DESC, somebody LIMIT ?
            """.formatted(OF_PLAYERS);
    private static final String REGARDS = Arrays.stream(Regard.values()).map(regard -> "'" + regard.word() + "'")
            .collect(Collectors.joining(", ", "(", ")"));
    private static final String SELECT_PAGE = selectPage("CASE WHEN source_kind = 'OBSERVED_EVENT' OR (topic IN ('"
            + ConversationRecollection.REGARD + "', '" + ConversationRecollection.RESIDENT_REGARD + "') AND summary IN " + REGARDS
            + ") THEN summary END");
    private static final String SELECT_PAGE_WITH_TALK = selectPage("summary");
    private final DataSource dataSource;

    /** Borrows the pool; construction reads nothing. */
    public JdbcMemorySummary(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** @param text what is selected as an entry's text; nothing else differs between two pages */
    private static String selectPage(String text) {
        return "SELECT source_kind, topic, with_player, confidential, source_occurred_epoch_second, source_occurred_nano, "
                + text + " AS shown, CASE WHEN " + JdbcCharacterMemoryRepository.LASTING + " THEN 1 ELSE 0 END AS lasting"
                + MEMORIES + " ORDER BY lasting DESC, commit_order DESC LIMIT ? OFFSET ?";
    }

    /**
     * Summarizes one character's memory; one that nothing is stored of reads as empty.
     *
     * @param talkText whether the text of what was said in a talk is read too
     * @param limit how many entries to page, 1 to {@link #MOST_ENTRIES}
     * @param offset how many entries to skip first
     */
    public CharacterMemorySummary read(UUID characterId, boolean talkText, int limit, int offset) throws SQLException {
        Objects.requireNonNull(characterId, "characterId");
        if (limit < 1 || limit > MOST_ENTRIES || offset < 0) {
            throw new IllegalArgumentException("A page holds 1.." + MOST_ENTRIES + " entries from offset 0 on.");
        }
        try (Connection connection = dataSource.getConnection()) {
            Map<Kind, Integer> kinds = new EnumMap<>(Kind.class);
            int total = 0;
            int confidences = 0;
            Optional<Instant> oldest = Optional.empty();
            Optional<Instant> newest = Optional.empty();
            for (JdbcCharacterMemoryRepository.Kept kept : JdbcCharacterMemoryRepository.Kept.values()) {
                try (PreparedStatement query = connection.prepareStatement(COUNT_KIND + kept.condition)) {
                    query.setObject(1, characterId);
                    try (ResultSet row = query.executeQuery()) {
                        row.next(); // An aggregate without GROUP BY always answers one row.
                        int entries = row.getInt("entries");
                        kinds.put(kept.kind, entries);
                        if (entries > 0) {
                            total += entries;
                            confidences += row.getInt("confidences");
                            Instant first = Instant.ofEpochSecond(row.getLong("oldest"));
                            Instant last = Instant.ofEpochSecond(row.getLong("newest"));
                            oldest = Optional.of(oldest.filter(first::isAfter).orElse(first));
                            newest = Optional.of(newest.filter(last::isBefore).orElse(last));
                        }
                    }
                }
            }
            return new CharacterMemorySummary(characterId, total, kinds, oldest, newest, confidences,
                    count(connection, "SELECT COUNT(*) FROM epicai_minds_player_meetings WHERE memory_identity = ?", characterId),
                    count(connection, "SELECT COUNT(*) FROM epicai_minds_player_deals WHERE memory_identity = ?", characterId),
                    topics(connection, characterId),
                    count(connection, "SELECT COUNT(DISTINCT with_player)" + MEMORIES, characterId),
                    counterparts(connection, characterId), page(connection, characterId, talkText, limit, offset));
        }
    }

    private static int count(Connection connection, String sql, UUID characterId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setObject(1, characterId);
            try (ResultSet row = query.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    private static List<Topic> topics(Connection connection, UUID characterId) throws SQLException {
        List<Topic> topics = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(COUNT_TOPICS)) {
            query.setObject(1, characterId);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    topics.add(new Topic(Optional.of(row.getString("about")).filter(word -> !word.isEmpty()),
                            row.getInt("entries"), Instant.ofEpochSecond(row.getLong("newest"))));
                }
            }
        }
        return topics;
    }

    private static List<Counterpart> counterparts(Connection connection, UUID characterId) throws SQLException {
        List<Counterpart> people = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(COUNT_PEOPLE)) {
            query.setObject(1, characterId);
            query.setObject(2, characterId);
            query.setInt(3, MOST_COUNTERPARTS);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    Who who = row.getInt("met") > 0 || row.getInt("as_player") > 0 ? Who.PLAYER
                            : row.getInt("characters") > 0 ? Who.RESIDENT : Who.OTHER;
                    people.add(new Counterpart(row.getObject("somebody", UUID.class), who, row.getInt("entries"),
                            Instant.ofEpochSecond(row.getLong("newest"))));
                }
            }
        }
        return people;
    }

    private static List<Entry> page(Connection connection, UUID characterId, boolean talkText, int limit, int offset)
            throws SQLException {
        List<Entry> page = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(talkText ? SELECT_PAGE_WITH_TALK : SELECT_PAGE)) {
            query.setObject(1, characterId);
            query.setInt(2, limit);
            query.setInt(3, offset);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    Optional<UUID> with = Optional.ofNullable(row.getObject("with_player", UUID.class));
                    boolean event = ActorMemorySource.Kind.OBSERVED_EVENT.name().equals(row.getString("source_kind"));
                    page.add(new Entry(event ? with.isPresent() ? Kind.DEED : Kind.LIFE : Kind.TALK,
                            Optional.ofNullable(row.getString("topic")), row.getInt("lasting") == 1, with,
                            row.getBoolean("confidential"), Instant.ofEpochSecond(row.getLong("source_occurred_epoch_second"),
                                    row.getInt("source_occurred_nano")),
                            Optional.ofNullable(row.getString("shown"))));
                }
            }
        }
        return page;
    }
}
