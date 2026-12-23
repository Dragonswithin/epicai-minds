package ai.epic.minds.memory;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;

/**
 * PostgreSQL character-memory store using transactional source receipts and bounded summaries.
 *
 * <p>All methods block on JDBC and belong on a caller-owned I/O executor. Each write locks one
 * character row, making deduplication, commit ordering, receipt insertion, summary insertion,
 * and pruning atomic across repository instances. Receipt hashes exclude actor attribution and
 * commit time so retries after a Core actor rebind remain duplicates. The first committed actor
 * remains historical provenance. Receipt rows have fixed-size payloads but their count grows
 * with unique sources to retain exact duplicate/conflict detection after summaries are pruned.
 *
 * <p>A character's memories are bounded and read by kind ({@link Kept}): what was said to it, what
 * a player did to it, and what its own body lived through. A write prunes only the oldest of its
 * own kind, and {@link #recall} returns the newest of each. Under one shared bound a day of
 * village life pushed out what players had told a resident, names included: on the test server the first
 * minutes of event memories left 8 of 46 conversation memories.
 *
 * <p>Within a kind, what is of somebody is bounded by that one ({@link #makeRoom}): an entry with
 * a counterpart prunes only the oldest entries of that same counterpart, never the newest name
 * the counterpart gave, its newest opinion, private acquaintance fold or player/resident regard. A character keeps entries of at most
 * {@link #PEOPLE} counterparts of a kind, the one last heard of longest ago being forgotten
 * whole. Under a bound shared by everybody a resident forgot a player, name and all, because its
 * neighbours had talked. What is of nobody, which is what its body lived through, keeps the one
 * bound for the character. {@link #recall} then reads, beside the newest of each kind, what is
 * kept of the ones a talk is with, the name of everyone still kept, and what is kept under the
 * names those ones gave, so that what a character holds of the one in front of it does not
 * depend on how much it has heard since. A talk may also ask after a name: what is kept under
 * its key is read like anything asked after, and so is what is kept of the few people whose
 * newest name goes by that key.
 *
 * <p>{@code src/main/resources/memory/character-memory-v1.sql} is the additive schema authority,
 * and versions 2 and 3 add counterpart/privacy and exact fold participation evidence. All run at every
 * start and change nothing on a current database; a version other than 3 afterwards is refused.
 * A legacy fold has no certified participation; no source membership is inferred from its time.
 * A receipt hash covers those three only when one is set, so an entry without them hashes as it
 * did before they existed.
 * PostgreSQL applies its DDL transactionally under a database advisory lock shared by installers.
 * Existing legacy tables are never accessed and no old identity is inferred.
 * Accepted promise facts use {@link JdbcPromiseHistory} in the same transaction as their source
 * receipts, independently of disposable prose. Exact settling receipts close follow-up; missing
 * settling prose never reopens a promise. Existing retained facts alone are backfilled, with no
 * reconstruction of already-pruned history. Epoch-second/nanosecond pairs preserve exact
 * {@link Instant} values across database precision.
 * H2 PostgreSQL mode exercises repository SQL offline without the PostgreSQL advisory lock or
 * transactional DDL guarantees. Other database products are unsupported.
 *
 * <p>The constructor starts no connection or worker. The lifecycle owner must drain operations
 * before {@link #close()}, which runs the supplied data-source closer at most once. Transactions,
 * the installer lock (key 1) and script reading follow {@link JdbcTransactions}: SQL errors roll
 * back writes and propagate. The repository logs no entries, credentials, or raw dialogue.
 */
public final class JdbcCharacterMemoryRepository implements CharacterMemoryRepository {
    private static final String SCHEMA_RESOURCE = "/memory/character-memory-v1.sql";
    /** Adds who a memory was with, its topic and whether it is a confidence, and marks the schema version 2. */
    private static final String MIGRATION_RESOURCE = "/memory/character-memory-v2.sql";
    private static final int SCHEMA_VERSION = 3;
    private static final int SCHEMA_LOCK_KEY = 1;
    /** The newest entries of one character that meet a condition; {@code %s} is that fixed condition. */
    private static final String SELECT_ENTRIES = """
            SELECT actor_id, memory_identity, source_id, source_kind,
                   source_occurred_epoch_second, source_occurred_nano, summary,
                   committed_epoch_second, committed_nano, with_player, topic, confidential, folded_sources, commit_order
            FROM epicai_minds_character_memories
            WHERE memory_identity = ? AND %s ORDER BY commit_order DESC LIMIT ?
            """;
    /** Limits {@link #SELECT_ENTRIES} to the entries of one counterpart, bound after the character. */
    private static final String OF_ONE = " AND with_player = ?";
    /** The rows that say what the character knows somebody as. */
    private static final String NAMES = "topic = '" + ConversationRecollection.NAME + "' AND with_player IS NOT NULL";
    /** Name rows read to find the newest of each counterpart: one who gave several names has several rows. */
    private static final int NAMES_READ = 4 * PEOPLE;
    /** What an entry's own counterpart never loses to newer entries of that counterpart. */
    private static final List<String> OUTLIVING = List.of(ConversationRecollection.NAME,
            ConversationRecollection.OPINION, ConversationRecollection.ACQUAINTANCE,
            ConversationRecollection.REGARD, ConversationRecollection.RESIDENT_REGARD, AppointmentAgreement.TOPIC);
    private static final String LATEST_OF_TOPIC = " AND NOT EXISTS (SELECT 1 FROM epicai_minds_character_memories newer"
            + " WHERE newer.memory_identity=epicai_minds_character_memories.memory_identity"
            + " AND newer.with_player=epicai_minds_character_memories.with_player"
            + " AND newer.topic=epicai_minds_character_memories.topic AND newer.source_kind<>'OBSERVED_EVENT'"
            + " AND newer.commit_order>epicai_minds_character_memories.commit_order)";
    /**
     * An entry {@link #makeRoom} keeps whatever its age: the newest of its counterpart under a topic
     * of {@link #OUTLIVING}. {@link JdbcMemorySummary} marks and sorts entries by it.
     */
    static final String LASTING = Kept.TALK.condition + " AND with_player IS NOT NULL AND topic IN ('"
            + String.join("', '", OUTLIVING) + "')" + LATEST_OF_TOPIC;
    private final AppointmentAuthority appointmentAuthority = new AppointmentAuthority();
    private final DataSource dataSource;
    private final Runnable closeDataSource;
    private final AtomicBoolean closed = new AtomicBoolean();

    public JdbcCharacterMemoryRepository(DataSource dataSource, Runnable closeDataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.closeDataSource = Objects.requireNonNull(closeDataSource, "closeDataSource");
    }

    /** Shared only with this lifecycle's appointment journal and server-thread admission keeper. */
    public AppointmentAuthority appointmentAuthority() {return appointmentAuthority;}

    @Override
    public void initializeSchema() throws SQLException {
        String schema = JdbcTransactions.readScript(SCHEMA_RESOURCE) + ";" + JdbcTransactions.readScript(MIGRATION_RESOURCE)
                + ";" + JdbcTransactions.readScript("/memory/character-memory-v3.sql")
                + ";" + JdbcTransactions.readScript("/memory/player-deals-v1.sql")
                + ";" + JdbcTransactions.readScript("/memory/player-meetings-v1.sql")
                + ";" + JdbcTransactions.readScript("/memory/village-history-v1.sql")
                + ";" + JdbcTransactions.readScript("/memory/promise-history-v1.sql")
                + ";" + JdbcTransactions.readScript("/memory/appointments-v1.sql")
                + ";" + JdbcTransactions.readScript("/memory/paid-talk-offers-v1.sql");
        transaction(connection -> {
            JdbcTransactions.lockSchemaInstallation(connection, SCHEMA_LOCK_KEY);
            try (Statement statement = connection.createStatement()) {
                // Version 1 is created when absent, then migrated; both scripts are no-ops on a current database.
                for (String sql : schema.split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql);
                    }
                }
                try (ResultSet version = statement.executeQuery(
                        "SELECT schema_version FROM epicai_minds_character_memory_schema"
                                + " WHERE schema_id = 'character-memory'")) {
                    if (!version.next() || version.getInt(1) != SCHEMA_VERSION) {
                        throw new SQLException("Unsupported character memory schema version.");
                    }
                }
            }
            JdbcPromiseHistory.backfill(connection);
            return null;
        });
    }

    @Override
    public MemoryWriteResult remember(ActorMemoryEntry entry, int retainedEntries) throws SQLException {
        Objects.requireNonNull(entry, "entry");
        requireLimit(retainedEntries, 1, "retainedEntries");
        String fingerprint = fingerprint(entry);
        return transaction(connection -> {
            long order = lockCharacter(connection, entry.memoryIdentity());
            String existing = existingFingerprint(connection, entry.memoryIdentity(), entry.source().sourceId());
            if (existing != null) {
                return existing.equals(fingerprint)
                        ? MemoryWriteResult.DUPLICATE : MemoryWriteResult.SOURCE_CONFLICT;
            }
            if (order == Long.MAX_VALUE) {
                throw new SQLException("Character memory commit order is exhausted.");
            }
            insertReceipt(connection, entry, fingerprint, order);
            insertEntry(connection, entry, order);
            JdbcPromiseHistory.record(connection, entry, order);
            JdbcAppointmentStore.record(connection, entry, order, appointmentAuthority);
            advanceOrder(connection, entry.memoryIdentity(), order);
            makeRoom(connection, entry, retainedEntries);
            return MemoryWriteResult.ACCEPTED;
        });
    }

    @Override
    public MemoryWriteResult rememberDeal(PlayerDealRecord deal, int retainedEntries) throws SQLException {
        Objects.requireNonNull(deal, "deal");
        requireLimit(retainedEntries, 1, "retainedEntries");
        return transaction(connection -> {
            long order = lockCharacter(connection, deal.memoryIdentity());
            MemoryWriteResult result = JdbcPlayerDeals.write(connection, deal, order, retainedEntries);
            if (result == MemoryWriteResult.ACCEPTED) {
                advanceOrder(connection, deal.memoryIdentity(), order);
            }
            return result;
        });
    }

    private static void advanceOrder(Connection connection, UUID identity, long order) throws SQLException {
        try (PreparedStatement advance = connection.prepareStatement(
                "UPDATE epicai_minds_memory_characters SET next_commit_order = ? WHERE memory_identity = ?")) {
            advance.setLong(1, order + 1);
            advance.setObject(2, identity);
            if (advance.executeUpdate() != 1) {
                throw new SQLException("Character memory ordering row disappeared.");
            }
        }
    }

    /**
     * Prunes after a write, inside its transaction. Only the oldest of the same kind makes room,
     * so an event never costs a conversation its memory, and of those only the entries of the
     * same counterpart, so one person's talk never costs another's. The newest name that
     * counterpart gave, its newest opinion and its latest private fold stay whatever their age: they are what the
     * character knows the person as and what it thinks of them. Then the character's people of
     * that kind are counted, and past {@link #PEOPLE} the one last heard of longest ago goes
     * whole. An entry of nobody makes room among the entries of nobody.
     */
    private void makeRoom(Connection connection, ActorMemoryEntry entry, int retainedEntries)
            throws SQLException {
        String kind = Kept.of(entry).condition;
        UUID identity = entry.memoryIdentity();
        if (entry.counterpart().isEmpty()) {
            try (PreparedStatement prune = connection.prepareStatement("""
                    DELETE FROM epicai_minds_character_memories
                    WHERE memory_identity = ? AND %1$s AND with_player IS NULL AND source_id NOT IN (
                        SELECT source_id FROM epicai_minds_character_memories
                        WHERE memory_identity = ? AND %1$s AND with_player IS NULL ORDER BY commit_order DESC LIMIT ?
                    )
                    """.formatted(kind))) {
                prune.setObject(1, identity);
                prune.setObject(2, identity);
                prune.setInt(3, retainedEntries);
                prune.executeUpdate();
            }
            return;
        }
        UUID counterpart = entry.counterpart().orElseThrow();
        StringBuilder sql = new StringBuilder("""
                DELETE FROM epicai_minds_character_memories
                WHERE memory_identity = ? AND %1$s AND with_player = ? AND source_id NOT IN (
                    SELECT source_id FROM epicai_minds_character_memories
                    WHERE memory_identity = ? AND %1$s AND with_player = ? ORDER BY commit_order DESC LIMIT ?
                )
                """.formatted(kind));
        for (int topic = 0; topic < OUTLIVING.size(); topic++) {
            sql.append("""
                     AND source_id NOT IN (
                        SELECT source_id FROM epicai_minds_character_memories
                        WHERE memory_identity = ? AND %1$s AND with_player = ? AND topic = ?
                        ORDER BY commit_order DESC LIMIT 1
                    )
                    """.formatted(kind));
        }
        try (PreparedStatement prune = connection.prepareStatement(sql.toString())) {
            int at = 0;
            prune.setObject(++at, identity);
            prune.setObject(++at, counterpart);
            prune.setObject(++at, identity);
            prune.setObject(++at, counterpart);
            prune.setInt(++at, retainedEntries);
            for (String topic : OUTLIVING) {
                prune.setObject(++at, identity);
                prune.setObject(++at, counterpart);
                prune.setString(++at, topic);
            }
            prune.executeUpdate();
        }
        List<UUID> forgotten = new ArrayList<>();
        try (PreparedStatement people = connection.prepareStatement("""
                SELECT with_player FROM epicai_minds_character_memories
                WHERE memory_identity = ? AND %s AND with_player IS NOT NULL
                GROUP BY with_player ORDER BY MAX(commit_order) DESC
                """.formatted(kind))) {
            people.setObject(1, identity);
            try (ResultSet rows = people.executeQuery()) {
                for (int kept = 0; rows.next(); kept++) {
                    if (kept >= PEOPLE) {
                        forgotten.add(rows.getObject(1, UUID.class));
                    }
                }
            }
        }
        for (UUID gone : forgotten) {
            try (PreparedStatement forget = connection.prepareStatement(
                    "DELETE FROM epicai_minds_character_memories WHERE memory_identity = ? AND " + kind
                            + " AND with_player = ?")) {
                forget.setObject(1, identity);
                forget.setObject(2, gone);
                forget.executeUpdate();
            }
            if (Kept.of(entry) == Kept.TALK) {
                JdbcPromiseHistory.forget(connection, identity, gone);
                JdbcAppointmentStore.supersede(connection, identity, gone, appointmentAuthority);
            }
        }
    }

    @Override
    public List<ActorMemoryEntry> recall(UUID memoryIdentity, int limit, Set<UUID> with) throws SQLException {
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        Set<UUID> asked = new LinkedHashSet<>(Objects.requireNonNull(with, "with"));
        requireLimit(limit, 0, "limit");
        if (asked.size() > MAX_WITH || asked.contains(null)) {
            throw new IllegalArgumentException("A recall asks after at most " + MAX_WITH + " counterparts.");
        }
        requireOpen();
        if (limit == 0) {
            return List.of();
        }
        // By commit order, which is unique for a character: an entry found twice is returned once.
        Map<Long, ActorMemoryEntry> recalled = new TreeMap<>((first, second) -> Long.compare(second, first));
        try (Connection connection = dataSource.getConnection()) {
            for (Kept kind : Kept.values()) {
                read(connection, kind.condition, memoryIdentity, null, limit, recalled);
            }
            // Whole relation projection needs lasting one-word state, not the newest prose page.
            // Select newest per counterpart/topic so one person's revisions cannot crowd out others.
            read(connection, Kept.TALK.condition + " AND with_player IS NOT NULL AND topic IN ('"
                    + ConversationRecollection.REGARD + "','" + ConversationRecollection.RESIDENT_REGARD
                    + "')" + LATEST_OF_TOPIC,
                    memoryIdentity, null, MOST_RELATIONS_RECALLED, recalled);
            read(connection, Kept.TALK.condition + " AND with_player IS NOT NULL AND topic='"
                    + AppointmentAgreement.TOPIC + "'" + LATEST_OF_TOPIC,
                    memoryIdentity, null, MOST_APPOINTMENTS_RECALLED, recalled);
            // What it knows people as: the newest name of each, and of the ones asked after the few before it.
            Map<Long, ActorMemoryEntry> names = new TreeMap<>((first, second) -> Long.compare(second, first));
            read(connection, NAMES, memoryIdentity, null, NAMES_READ, names);
            Map<UUID, List<String>> given = new HashMap<>();
            Set<UUID> goingBy = new LinkedHashSet<>(); // The keys of the names the ones asked after gave.
            Set<UUID> named = new LinkedHashSet<>(); // Others whose newest name goes by a key that was asked after.
            for (Map.Entry<Long, ActorMemoryEntry> row : names.entrySet()) {
                UUID who = row.getValue().counterpart().orElseThrow();
                String name = row.getValue().summary();
                List<String> theirs = given.get(who);
                if (theirs == null) {
                    if (given.size() >= PEOPLE && !asked.contains(who)) {
                        continue;
                    }
                    given.put(who, theirs = new ArrayList<>());
                } else if (!asked.contains(who) || theirs.size() == NAMES_FOLLOWED
                        || theirs.stream().anyMatch(name::equalsIgnoreCase)) {
                    continue;
                }
                theirs.add(name);
                recalled.put(row.getKey(), row.getValue());
                if (asked.contains(who)) {
                    NameKey.id(name).filter(key -> !asked.contains(key)).ifPresent(goingBy::add);
                } else if (named.size() < NAMED_FOLLOWED && NameKey.id(name).filter(asked::contains).isPresent()) {
                    named.add(who);
                }
            }
            for (UUID one : asked) {
                read(connection, Kept.TALK.condition + OF_ONE, memoryIdentity, one, limit, recalled);
                read(connection, Kept.DEED.condition + OF_ONE, memoryIdentity, one, limit, recalled);
                // Consolidated knowledge is retained apart from disposable prose. Ask it only for
                // explicit counterparts; TurnMemories still excludes it from all hearsay.
                read(connection, Kept.TALK.condition + OF_ONE + " AND topic = '"
                        + ConversationRecollection.ACQUAINTANCE + "'", memoryIdentity, one, 1, recalled);
                read(connection, Kept.TALK.condition + OF_ONE + " AND topic = '"
                        + ConversationRecollection.OPINION + "'", memoryIdentity, one, 1, recalled);
            }
            for (UUID one : named) {
                read(connection, Kept.TALK.condition + OF_ONE, memoryIdentity, one, limit, recalled);
                read(connection, Kept.DEED.condition + OF_ONE, memoryIdentity, one, limit, recalled);
            }
            // What it has been told of whoever goes by those names: talk only, a name does nothing.
            for (UUID key : goingBy) {
                read(connection, Kept.TALK.condition + OF_ONE, memoryIdentity, key, limit, recalled);
            }
            JdbcPromiseHistory.recall(connection, memoryIdentity, asked, recalled);
            JdbcPlayerDeals.recall(connection, memoryIdentity, limit, asked, recalled);
            JdbcPlayerMeetings.recall(connection, memoryIdentity, asked, recalled);
        }
        return List.copyOf(recalled.values());
    }

    @Override
    public Optional<Set<UUID>> knownPlayerEvidence(UUID memoryIdentity) throws SQLException {
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        requireOpen();
        try (Connection connection = dataSource.getConnection()) {
            return JdbcPlayerMeetings.positivePlayers(connection, memoryIdentity);
        }
    }

    @Override
    public MemoryWriteResult rememberMeeting(PlayerMeeting meeting) throws SQLException {
        Objects.requireNonNull(meeting, "meeting");
        return transaction(connection -> {
            long order = lockCharacter(connection, meeting.characterId());
            MemoryWriteResult result = JdbcPlayerMeetings.write(connection, meeting, order);
            if (result == MemoryWriteResult.ACCEPTED) {
                advanceOrder(connection, meeting.characterId(), order);
            }
            return result;
        });
    }

    /**
     * Reads the newest entries of one character that meet a fixed condition into {@code into}, by
     * commit order.
     *
     * @param condition a constant of this class, never built from input
     * @param one the counterpart the condition's {@link #OF_ONE} is bound to, or null without it
     */
    private static void read(Connection connection, String condition, UUID memoryIdentity, UUID one, int limit,
                             Map<Long, ActorMemoryEntry> into) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(SELECT_ENTRIES.formatted(condition))) {
            int at = 0;
            query.setObject(++at, memoryIdentity);
            if (one != null) {
                query.setObject(++at, one);
            }
            query.setInt(++at, limit);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    try {
                        into.put(rows.getLong("commit_order"), readEntry(rows));
                    } catch (RuntimeException failure) {
                        throw new SQLException("Character memory contains an invalid stored entry.", failure);
                    }
                }
            }
        }
    }

    /**
     * The kinds a character's memories are kept and read by, each under its own bound.
     * {@link #condition} is a fixed SQL condition over one memory row, never built from input;
     * {@link JdbcMemorySummary} counts by the same ones and names them by {@link #kind}.
     */
    enum Kept {
        /** What was said to the character, or by it: a conversation's memories, opinions and names. */
        TALK("source_kind <> 'OBSERVED_EVENT'", CharacterMemorySummary.Kind.TALK),
        /** What a player did to it or with it: an event stored with that player. */
        DEED("source_kind = 'OBSERVED_EVENT' AND with_player IS NOT NULL", CharacterMemorySummary.Kind.DEED),
        /** What its own body lived through, with no player in it. */
        LIFE("source_kind = 'OBSERVED_EVENT' AND with_player IS NULL", CharacterMemorySummary.Kind.LIFE);

        final String condition;
        final CharacterMemorySummary.Kind kind;

        Kept(String condition, CharacterMemorySummary.Kind kind) {
            this.condition = condition;
            this.kind = kind;
        }

        static Kept of(ActorMemoryEntry entry) {
            if (entry.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT) {
                return TALK;
            }
            return entry.counterpart().isPresent() ? DEED : LIFE;
        }
    }

    @Override
    public void close() throws SQLException {
        if (closed.compareAndSet(false, true)) {
            appointmentAuthority.revokeAll();
            try {
                closeDataSource.run();
            } catch (RuntimeException failure) {
                throw new SQLException("Could not close character memory connection resources.", failure);
            }
        }
    }

    private long lockCharacter(Connection connection, UUID identity) throws SQLException {
        Long existing = lockedCommitOrder(connection, identity);
        if (existing != null) {
            return existing;
        }
        Savepoint beforeInsert = connection.setSavepoint();
        try (PreparedStatement create = connection.prepareStatement(
                "INSERT INTO epicai_minds_memory_characters (memory_identity, next_commit_order) VALUES (?, 1)")) {
            create.setObject(1, identity);
            create.executeUpdate();
        } catch (SQLException failure) {
            connection.rollback(beforeInsert);
            if (!"23505".equals(failure.getSQLState())) {
                throw failure;
            }
        } finally {
            connection.releaseSavepoint(beforeInsert);
        }
        Long created = lockedCommitOrder(connection, identity);
        if (created == null) {
            throw new SQLException("Character memory ordering row is missing.");
        }
        return created;
    }

    private static Long lockedCommitOrder(Connection connection, UUID identity) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT next_commit_order FROM epicai_minds_memory_characters WHERE memory_identity = ? FOR UPDATE")) {
            lock.setObject(1, identity);
            try (ResultSet row = lock.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                if (row.getLong(1) < 1) {
                    throw new SQLException("Character memory ordering row is invalid.");
                }
                return row.getLong(1);
            }
        }
    }

    private static String existingFingerprint(Connection connection, UUID identity, UUID source) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT payload_sha256 FROM epicai_minds_character_memory_receipts"
                        + " WHERE memory_identity = ? AND source_id = ?")) {
            query.setObject(1, identity);
            query.setObject(2, source);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        }
    }

    /** Transaction-local acknowledgement against this repository's original durable payload fingerprint. */
    static boolean receiptAccepted(Connection connection, ActorMemoryEntry exact) throws SQLException {
        return fingerprint(exact).equals(existingFingerprint(connection, exact.memoryIdentity(), exact.source().sourceId()));
    }

    private static void insertReceipt(
            Connection connection, ActorMemoryEntry entry, String fingerprint, long order
    ) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO epicai_minds_character_memory_receipts"
                        + " (memory_identity, source_id, payload_sha256, commit_order) VALUES (?, ?, ?, ?)")) {
            insert.setObject(1, entry.memoryIdentity());
            insert.setObject(2, entry.source().sourceId());
            insert.setString(3, fingerprint);
            insert.setLong(4, order);
            insert.executeUpdate();
        }
    }

    private static void insertEntry(Connection connection, ActorMemoryEntry entry, long order) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO epicai_minds_character_memories (
                    memory_identity, source_id, actor_id, source_kind,
                    source_occurred_epoch_second, source_occurred_nano, summary,
                    committed_epoch_second, committed_nano, commit_order, with_player, topic, confidential, folded_sources
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setObject(1, entry.memoryIdentity());
            insert.setObject(2, entry.source().sourceId());
            insert.setObject(3, entry.actorId());
            insert.setString(4, entry.source().kind().name());
            insert.setLong(5, entry.source().occurredAt().getEpochSecond());
            insert.setInt(6, entry.source().occurredAt().getNano());
            insert.setString(7, entry.summary());
            insert.setLong(8, entry.committedAt().getEpochSecond());
            insert.setInt(9, entry.committedAt().getNano());
            insert.setLong(10, order);
            insert.setObject(11, entry.counterpart().orElse(null));
            insert.setString(12, entry.topic().orElse(null));
            insert.setBoolean(13, entry.confidential());
            insert.setString(14, FoldSourceCoverage.encode(entry.foldedSources()));
            insert.executeUpdate();
        }
    }

    static ActorMemoryEntry readEntry(ResultSet row) throws SQLException {
        return new ActorMemoryEntry(row.getObject("actor_id", UUID.class),
                row.getObject("memory_identity", UUID.class),
                new ActorMemorySource(row.getObject("source_id", UUID.class),
                        ActorMemorySource.Kind.valueOf(row.getString("source_kind")),
                        Instant.ofEpochSecond(row.getLong("source_occurred_epoch_second"),
                                row.getInt("source_occurred_nano"))),
                row.getString("summary"),
                Instant.ofEpochSecond(row.getLong("committed_epoch_second"), row.getInt("committed_nano")),
                Optional.ofNullable(row.getObject("with_player", UUID.class)),
                Optional.ofNullable(row.getString("topic")), row.getBoolean("confidential"), FoldSourceCoverage.decode(row.getString("folded_sources")));
    }

    private <T> T transaction(JdbcTransactions.Work<T> operation) throws SQLException {
        requireOpen();
        return JdbcTransactions.run(dataSource, operation);
    }

    private void requireOpen() throws SQLException {
        if (closed.get()) {
            throw new SQLException("Character memory repository is closed.");
        }
    }

    private static void requireLimit(int value, int minimum, String name) {
        if (value < minimum || value > 128) {
            throw new IllegalArgumentException(name + " must be between " + minimum + " and 128.");
        }
    }

    private static String fingerprint(ActorMemoryEntry entry) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream payload = new DataOutputStream(bytes)) {
                payload.writeUTF(entry.source().kind().name());
                payload.writeLong(entry.source().occurredAt().getEpochSecond());
                payload.writeInt(entry.source().occurredAt().getNano());
                payload.writeUTF(entry.summary());
                // Written only when set, so an entry without them keeps the fingerprint it had before they existed.
                if (entry.counterpart().isPresent() || entry.topic().isPresent() || entry.confidential()) {
                    payload.writeUTF(entry.counterpart().map(UUID::toString).orElse(""));
                    payload.writeUTF(entry.topic().orElse(""));
                    payload.writeBoolean(entry.confidential());
                }
                if (entry.foldedSources().isPresent()) {
                    payload.writeUTF("exact-fold-sources-v1");
                    payload.writeUTF(FoldSourceCoverage.encode(entry.foldedSources()));
                }
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Could not fingerprint character memory evidence.", failure);
        }
    }
}
