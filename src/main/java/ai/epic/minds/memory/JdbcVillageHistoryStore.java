package ai.epic.minds.memory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/** Transactional confirmed-publication inbox/history. Shares the memory pool, never owns its closer. */
public final class JdbcVillageHistoryStore implements VillageHistoryStore {
    private static final String COLUMNS = "source_id,event_id,world_id,event_sequence,village_key,payload,payload_hash";
    private final DataSource data;

    public JdbcVillageHistoryStore(DataSource data) { this.data = Objects.requireNonNull(data, "data"); }

    @Override public void archive(UUID source, long through, List<VillageHistoryEvent> events, Set<Gap> gaps)
            throws SQLException {
        Objects.requireNonNull(source, "source");
        List<VillageHistoryEvent> batch = List.copyOf(events);
        Set<Gap> missing = Set.copyOf(gaps);
        if (through < 0 || batch.size() > 16) throw new IllegalArgumentException("Invalid village history page.");
        long last = 0;
        for (var event : batch) {
            if (!event.sourceId().equals(source) || event.sequence() <= last || event.sequence() > through) {
                throw new IllegalArgumentException("Invalid village publication order.");
            }
            last = event.sequence();
        }
        JdbcTransactions.run(data, connection -> {
            // A lost cursor reply must not permit a different publisher to replace accepted facts.
            // Automatic world reset clears both histories before another source is admitted.
            try (PreparedStatement prior = connection.prepareStatement("SELECT source_id FROM epicai_minds_village_history"
                    + " UNION SELECT source_id FROM epicai_minds_village_history_gaps")) {
                try (ResultSet rows = prior.executeQuery()) {
                    while (rows.next()) {
                        if (!source.equals(rows.getObject(1, UUID.class))) throw new SQLException("Village publication source replaced.");
                    }
                }
            }
            for (var event : batch) insert(connection, event);
            for (Gap gap : missing) {
                try (PreparedStatement find = connection.prepareStatement("SELECT disposition FROM"
                        + " epicai_minds_village_history_gaps WHERE source_id=? AND through_sequence=? AND reason=?")) {
                    find.setObject(1, source); find.setLong(2, through); find.setString(3, gap.name());
                    try (ResultSet row = find.executeQuery()) { if (row.next()) continue; }
                }
                try (PreparedStatement add = connection.prepareStatement("INSERT INTO epicai_minds_village_history_gaps"
                        + " (source_id,through_sequence,reason,disposition) VALUES (?,?,?,'CONFIRMED_FACTS_ONLY')")) {
                    add.setObject(1, source); add.setLong(2, through); add.setString(3, gap.name()); add.executeUpdate();
                }
            }
            return null;
        });
    }

    private static void insert(Connection connection, VillageHistoryEvent event) throws SQLException {
        String payload = VillageHistoryCodec.encode(event);
        String fingerprint = VillageHistoryCodec.hash(payload);
        try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                + " FROM epicai_minds_village_history WHERE source_id=? AND (event_id=? OR event_sequence=?) FOR UPDATE")) {
            select.setObject(1, event.sourceId()); select.setObject(2, event.eventId()); select.setLong(3, event.sequence());
            try (ResultSet rows = select.executeQuery()) {
                if (rows.next()) {
                    VillageHistoryEvent existing = read(rows);
                    if (!existing.equals(event) || rows.next()) throw new SQLException("Village publication source conflict.");
                    return;
                }
            }
        }
        try (PreparedStatement add = connection.prepareStatement("INSERT INTO epicai_minds_village_history"
                + " (source_id,event_id,world_id,event_sequence,village_key,payload,payload_hash) VALUES (?,?,?,?,?,?,?)")) {
            add.setObject(1, event.sourceId()); add.setObject(2, event.eventId()); add.setObject(3, event.worldId());
            add.setLong(4, event.sequence()); add.setString(5, event.villageKey()); add.setString(6, payload);
            add.setString(7, fingerprint); add.executeUpdate();
        }
    }

    @Override public List<VillageHistoryEvent> pending(int limit) throws SQLException {
        requireLimit(limit);
        return JdbcTransactions.run(data, connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                    + " FROM epicai_minds_village_history WHERE projected=FALSE ORDER BY archive_order LIMIT ?")) {
                select.setInt(1, limit); return collect(select);
            }
        });
    }

    @Override public void projected(VillageHistoryEvent event) throws SQLException {
        Objects.requireNonNull(event, "event");
        if (!event.projectionKnown()) throw new IllegalArgumentException("Unknown historical projection cannot be acknowledged.");
        JdbcTransactions.run(data, connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                    + " FROM epicai_minds_village_history WHERE source_id=? AND event_id=? FOR UPDATE")) {
                select.setObject(1, event.sourceId()); select.setObject(2, event.eventId());
                try (ResultSet row = select.executeQuery()) {
                    if (!row.next() || !read(row).equals(event)) throw new SQLException("Village projection evidence missing or changed.");
                }
            }
            try (PreparedStatement update = connection.prepareStatement("UPDATE epicai_minds_village_history"
                    + " SET projected=TRUE WHERE source_id=? AND event_id=? AND payload_hash=?")) {
                update.setObject(1, event.sourceId()); update.setObject(2, event.eventId());
                update.setString(3, VillageHistoryCodec.hash(VillageHistoryCodec.encode(event)));
                if (update.executeUpdate() != 1) throw new SQLException("Village projection evidence missing or changed.");
            }
            return null;
        });
    }

    @Override public List<VillageHistoryEvent> history(UUID worldId, String villageKey, int limit) throws SQLException {
        Objects.requireNonNull(worldId, "worldId"); Objects.requireNonNull(villageKey, "villageKey"); requireLimit(limit);
        return JdbcTransactions.run(data, connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS
                    + " FROM epicai_minds_village_history WHERE world_id=? AND village_key=? ORDER BY archive_order DESC LIMIT ?")) {
                select.setObject(1, worldId); select.setString(2, villageKey); select.setInt(3, limit); return collect(select);
            }
        });
    }

    private static List<VillageHistoryEvent> collect(PreparedStatement select) throws SQLException {
        var events = new ArrayList<VillageHistoryEvent>();
        try (ResultSet rows = select.executeQuery()) { while (rows.next()) events.add(read(rows)); }
        return List.copyOf(events);
    }

    private static VillageHistoryEvent read(ResultSet row) throws SQLException {
        String payload = row.getString(6);
        if (!VillageHistoryCodec.hash(payload).equals(row.getString(7))) throw new SQLException("Village history hash mismatch.");
        try {
            VillageHistoryEvent event = VillageHistoryCodec.decode(payload);
            if (!event.sourceId().equals(row.getObject(1, UUID.class)) || !event.eventId().equals(row.getObject(2, UUID.class))
                    || !event.worldId().equals(row.getObject(3, UUID.class)) || event.sequence() != row.getLong(4)
                    || !event.villageKey().equals(row.getString(5))) throw new SQLException("Village history index mismatch.");
            return event;
        } catch (RuntimeException corrupt) { throw new SQLException("Unreadable confirmed village history.", corrupt); }
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("History limit must be 1..128.");
    }
}
