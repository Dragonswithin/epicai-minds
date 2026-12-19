package ai.epic.minds.memory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Empties this plugin's world-bound tables once for each replacement of the world its residents
 * live in ("Automatic on a new world"), and keeps a durable marker of every
 * replacement handled.
 *
 * <p>Core decides replacements and keeps every one it has noticed; this plugin never compares a
 * world it recorded itself (team-lead, 2026-11-15). The marker is the set of ids each replaced
 * world had before it was replaced, by world key: world ids are random and never reused, so a
 * replacement is known as handled even if Core's own record of generations were wiped and began
 * again at 1 (core-opus and minds-review, 2026-11-15). {@code src/main/resources/memory/world-v2.sql}
 * is the additive schema authority, installed under its own advisory key (5) with
 * {@link JdbcTransactions}; installing it also moves version 1's one row, the last replacement
 * handled by generation, into the set, keeps that generation as a floor, and drops version 1's
 * table. Version 1 meant every replacement of its world up to that generation, so the first
 * reconcile after the move marks every listed replacement at or below the floor handled without
 * clearing, and then drops the floor (minds-review, 2026-11-15).
 *
 * <p>The plugin calls {@link #reconcile} once at start, on its startup worker, after every schema
 * is installed and before durable memory, character sheets or the ingestion cursor are read, with
 * every replacement Core reports of that world. None reported, or none whose previous id is
 * unhandled, clears nothing and writes nothing, as on a fresh install. Any unhandled one, a
 * missing marker included, empties {@link #WORLD_BOUND} in foreign-key order once and adds every
 * unhandled one to the marker, in one transaction, so a failure leaves both the data and the
 * marker as they were and the next start tries again. The spend ledger and every schema version
 * row are never touched. Every method blocks on JDBC; this store never closes the pool.
 */
public final class JdbcWorldReset {
    /** The tables a replaced world empties, children before the rows they refer to. */
    public static final List<String> WORLD_BOUND = List.of(
            "epicai_minds_village_history",
            "epicai_minds_village_history_gaps",
            "epicai_minds_promise_history",
            "epicai_minds_appointments",
            "epicai_minds_paid_talk_offers",
            "epicai_minds_player_meetings",
            "epicai_minds_player_deals",
            "epicai_minds_player_deal_receipts",
            "epicai_minds_character_memories",
            "epicai_minds_character_memory_receipts",
            "epicai_minds_memory_characters",
            "epicai_minds_personas",
            "epicai_minds_ingestion_gaps", "epicai_minds_ingestion_cursors");
    private static final String SCHEMA_RESOURCE = "/memory/world-v2.sql";
    private static final int SCHEMA_LOCK_KEY = 5;
    private static final int SCHEMA_VERSION = 2;
    private static final String VERSION_ONE_TABLE = "epicai_minds_world_replacement";
    private final DataSource dataSource;

    public JdbcWorldReset(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /**
     * One replacement of a world as Core reported it, projected into this plugin.
     *
     * @param worldKey the world's namespaced key, such as {@code minecraft:overworld}
     * @param previousId the world's id before it was replaced; what marks the replacement handled
     * @param currentId its id after, when Core knew it
     * @param generation Core's count for that key, for the operator's line only
     * @param noticedAt when Core noticed the replacement
     */
    public record Replacement(String worldKey, UUID previousId, Optional<UUID> currentId, long generation,
                             Instant noticedAt) {
        public Replacement {
            Objects.requireNonNull(worldKey, "worldKey");
            Objects.requireNonNull(previousId, "previousId");
            Objects.requireNonNull(currentId, "currentId");
            Objects.requireNonNull(noticedAt, "noticedAt");
            if (worldKey.isBlank() || worldKey.length() > 128 || generation < 1) {
                throw new IllegalArgumentException("A replacement names a world key of 1..128 characters and a"
                        + " generation of at least 1.");
            }
        }
    }

    /**
     * What Core reported at this start of replacements of the residents' world.
     *
     * @param read whether Core could be read at all; when not, nothing is compared or cleared
     * @param replacements every replacement of that world Core reports, oldest first
     */
    public record Report(boolean read, List<Replacement> replacements) {
        /** Core could not be read. */
        public static final Report UNREAD = new Report(false, List.of());

        public Report {
            replacements = List.copyOf(replacements);
            if (!read && !replacements.isEmpty()) {
                throw new IllegalArgumentException("An unread report holds no replacement.");
            }
        }

        /** The report of one world from every replacement Core keeps, whichever world the others are of. */
        public static Report of(String worldKey, List<Replacement> every) {
            Objects.requireNonNull(worldKey, "worldKey");
            return new Report(true, every.stream().filter(replacement -> replacement.worldKey().equals(worldKey))
                    .toList());
        }
    }

    /** What a start found. */
    public enum Kind {
        /** Core reports no replacement of the world: nothing is cleared or written. */
        NONE_REPORTED,
        /** Every replacement Core reports was handled at an earlier start: nothing is cleared. */
        ALREADY_HANDLED,
        /** A replacement not yet handled: the world-bound tables are emptied and the marker written. */
        CLEARED
    }

    /**
     * @param unhandled the replacements this start found not yet handled, oldest first; empty
     *     unless {@link Kind#CLEARED}
     * @param cleared each emptied table and how many rows it held, in the order emptied; empty
     *     unless {@link Kind#CLEARED}
     */
    public record Outcome(Kind kind, List<Replacement> unhandled, Map<String, Long> cleared) {
        public Outcome {
            Objects.requireNonNull(kind, "kind");
            unhandled = List.copyOf(unhandled);
            cleared = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(cleared));
        }
    }

    /** Installs or verifies the marker schema, moving version 1's row into it, without changing other tables. */
    public void initializeSchema() throws SQLException {
        String schema = JdbcTransactions.readScript(SCHEMA_RESOURCE);
        JdbcTransactions.run(dataSource, connection -> {
            JdbcTransactions.lockSchemaInstallation(connection, SCHEMA_LOCK_KEY);
            try (Statement statement = connection.createStatement()) {
                for (String sql : schema.split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql);
                    }
                }
                if (exists(connection, VERSION_ONE_TABLE)) {
                    // Version 1 handled every replacement of its world up to its generation: its row is one
                    // handled previous id, and its generation a floor for the next reconcile.
                    statement.executeUpdate("INSERT INTO epicai_minds_world_replacements_handled (world_key, previous_id,"
                            + " current_id, noticed_at, handled_at) SELECT world_key, previous_id, current_id, noticed_at,"
                            + " handled_at FROM " + VERSION_ONE_TABLE + " old WHERE NOT EXISTS (SELECT 1 FROM"
                            + " epicai_minds_world_replacements_handled handled WHERE handled.world_key = old.world_key"
                            + " AND handled.previous_id = old.previous_id)");
                    statement.executeUpdate("INSERT INTO epicai_minds_world_generation_floor (world_key, generation)"
                            + " SELECT world_key, generation FROM " + VERSION_ONE_TABLE + " old WHERE NOT EXISTS"
                            + " (SELECT 1 FROM epicai_minds_world_generation_floor floor WHERE floor.world_key ="
                            + " old.world_key)");
                    statement.executeUpdate("DROP TABLE " + VERSION_ONE_TABLE);
                }
                try (ResultSet version = statement.executeQuery(
                        "SELECT schema_version FROM epicai_minds_character_memory_schema WHERE schema_id = 'world'")) {
                    if (version.next() && version.getInt(1) > SCHEMA_VERSION) {
                        throw new SQLException("Unsupported world replacement schema version.");
                    }
                }
                statement.executeUpdate("DELETE FROM epicai_minds_character_memory_schema WHERE schema_id = 'world'");
                statement.executeUpdate("INSERT INTO epicai_minds_character_memory_schema (schema_id, schema_version)"
                        + " VALUES ('world', " + SCHEMA_VERSION + ")");
            }
            return null;
        });
    }

    /**
     * Whether a table is visible to this connection by its unqualified name, as the statements
     * that use it would resolve it: PostgreSQL's {@code to_regclass} on its search path, not JDBC
     * metadata across every schema (minds-review, 2026-11-15: a false answer would skip the
     * migration and clear everything); offline H2 by its current schema.
     */
    private static String key(Replacement replacement) {
        return replacement.worldKey() + " " + replacement.previousId();
    }

    /** Adds these replacements to the marker, the same id reported twice once. */
    private static void mark(Connection connection, List<Replacement> replacements, Instant handledAt)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO"
                + " epicai_minds_world_replacements_handled (world_key, previous_id, current_id, noticed_at,"
                + " handled_at) VALUES (?, ?, ?, ?, ?)")) {
            Set<String> added = new HashSet<>();
            for (Replacement replacement : replacements) {
                if (!added.add(key(replacement))) {
                    continue;
                }
                insert.setString(1, replacement.worldKey());
                insert.setObject(2, replacement.previousId());
                insert.setObject(3, replacement.currentId().orElse(null));
                insert.setTimestamp(4, Timestamp.from(replacement.noticedAt()));
                insert.setTimestamp(5, Timestamp.from(handledAt));
                insert.executeUpdate();
            }
        }
    }

    private static boolean exists(Connection connection, String table) throws SQLException {
        boolean postgres = "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName());
        try (PreparedStatement query = connection.prepareStatement(postgres
                ? "SELECT to_regclass(?) IS NOT NULL"
                : "SELECT COUNT(*) > 0 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = CURRENT_SCHEMA"
                        + " AND TABLE_NAME = ?")) {
            query.setString(1, table);
            try (ResultSet row = query.executeQuery()) {
                return row.next() && row.getBoolean(1);
            }
        }
    }

    /**
     * Empties the world-bound tables and adds to the marker when Core reports a replacement of
     * the residents' world whose previous id has not been handled; one transaction.
     */
    public Outcome reconcile(Report report, Instant handledAt) throws SQLException {
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(handledAt, "handledAt");
        if (report.replacements().isEmpty()) {
            return new Outcome(Kind.NONE_REPORTED, List.of(), Map.of());
        }
        return JdbcTransactions.run(dataSource, connection -> {
            Set<String> handled = new HashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT world_key, previous_id FROM"
                         + " epicai_minds_world_replacements_handled FOR UPDATE")) {
                while (rows.next()) {
                    handled.add(rows.getString(1) + " " + rows.getObject(2, UUID.class));
                }
            }
            Map<String, Long> floors = new java.util.HashMap<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT world_key, generation FROM"
                         + " epicai_minds_world_generation_floor FOR UPDATE")) {
                while (rows.next()) {
                    floors.put(rows.getString(1), rows.getLong(2));
                }
            }
            List<Replacement> covered = report.replacements().stream()
                    .filter(replacement -> !handled.contains(key(replacement))
                            && replacement.generation() <= floors.getOrDefault(replacement.worldKey(), 0L))
                    .toList();
            if (!floors.isEmpty()) {
                // Version 1's meaning, kept once: what it had handled is marked so by id, without clearing.
                mark(connection, covered, handledAt);
                covered.forEach(replacement -> handled.add(key(replacement)));
                try (Statement statement = connection.createStatement()) {
                    statement.executeUpdate("DELETE FROM epicai_minds_world_generation_floor");
                }
            }
            List<Replacement> unhandled = report.replacements().stream()
                    .filter(replacement -> !handled.contains(key(replacement)))
                    .toList();
            if (unhandled.isEmpty()) {
                return new Outcome(Kind.ALREADY_HANDLED, List.of(), Map.of());
            }
            Map<String, Long> cleared = new LinkedHashMap<>();
            try (Statement statement = connection.createStatement()) {
                for (String table : WORLD_BOUND) {
                    try (ResultSet count = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                        count.next();
                        cleared.put(table, count.getLong(1));
                    }
                    statement.executeUpdate("DELETE FROM " + table);
                }
            }
            mark(connection, unhandled, handledAt);
            return new Outcome(Kind.CLEARED, unhandled, cleared);
        });
    }
}
