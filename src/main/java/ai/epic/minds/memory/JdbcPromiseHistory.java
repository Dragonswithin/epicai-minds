package ai.epic.minds.memory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Accepted seven-day promises apart from disposable prose; exact settlement receipts remain the authority. */
final class JdbcPromiseHistory {
    private static final String FIELDS = "actor_id,memory_identity,source_id,"
            + "'PUBLISHED_DIALOGUE_SUMMARY' AS source_kind,source_occurred_epoch_second,source_occurred_nano,summary,"
            + "committed_epoch_second,committed_nano,commit_order,with_player,'promise' AS topic,confidential,NULL AS folded_sources";
    private JdbcPromiseHistory() { }

    /** Retain only actual still-present legacy facts; pruned history cannot be reconstructed. */
    static void backfill(Connection connection) throws SQLException {
        var existing = new ArrayList<Map.Entry<Long, ActorMemoryEntry>>();
        try (PreparedStatement select = connection.prepareStatement("SELECT m.* FROM epicai_minds_character_memories m"
                + " WHERE topic='promise' AND with_player IS NOT NULL AND source_kind='PUBLISHED_DIALOGUE_SUMMARY'"
                + " AND NOT EXISTS (SELECT 1 FROM epicai_minds_promise_history p"
                + " WHERE p.memory_identity=m.memory_identity AND p.source_id=m.source_id) ORDER BY commit_order")) {
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) existing.add(Map.entry(rows.getLong("commit_order"), JdbcCharacterMemoryRepository.readEntry(rows)));
            }
        }
        for (var fact : existing) record(connection, fact.getValue(), fact.getKey());
    }

    /** Whole-person TALK forgetting removes its typed promise prose, never opaque retry receipts. */
    static void forget(Connection connection, UUID character, UUID counterpart) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM epicai_minds_promise_history"
                + " WHERE memory_identity=? AND with_player=?")) {
            delete.setObject(1, character); delete.setObject(2, counterpart); delete.executeUpdate();
        }
    }

    /** Same transaction as ordinary source receipt, entry and character order; any failure rolls them all back. */
    static void record(Connection connection, ActorMemoryEntry entry, long order) throws SQLException {
        // A code-derived closing identity is reserved for that same player's accepted settling line.
        try (PreparedStatement scope = connection.prepareStatement("SELECT with_player FROM epicai_minds_promise_history"
                + " WHERE memory_identity=? AND settlement_source_id=?")) {
            scope.setObject(1, entry.memoryIdentity()); scope.setObject(2, entry.source().sourceId());
            try (ResultSet row = scope.executeQuery()) {
                if (row.next() && (entry.topic().filter(ConversationRecollection.PROMISE_SETTLED::equals).isEmpty()
                        || entry.counterpart().filter(row.getObject(1, UUID.class)::equals).isEmpty()
                        || entry.source().kind() != ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY)) {
                    throw new SQLException("Promise closing identity does not match its actual counterpart/kind.");
                }
            }
        }
        if (entry.topic().filter(ConversationMemory.PROMISE::equals).isPresent()
                && entry.counterpart().isPresent() && entry.source().kind() == ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY) {
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO epicai_minds_promise_history"
                    + " (memory_identity,source_id,settlement_source_id,actor_id,with_player,source_occurred_epoch_second,"
                    + "source_occurred_nano,summary,committed_epoch_second,committed_nano,commit_order,confidential)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                insert.setObject(1, entry.memoryIdentity()); insert.setObject(2, entry.source().sourceId());
                insert.setObject(3, ConversationRecollection.settledPromiseSourceId(entry.source().sourceId()));
                insert.setObject(4, entry.actorId()); insert.setObject(5, entry.counterpart().orElseThrow());
                insert.setLong(6, entry.source().occurredAt().getEpochSecond()); insert.setInt(7, entry.source().occurredAt().getNano());
                insert.setString(8, entry.summary()); insert.setLong(9, entry.committedAt().getEpochSecond());
                insert.setInt(10, entry.committedAt().getNano()); insert.setLong(11, order); insert.setBoolean(12, entry.confidential());
                insert.executeUpdate();
            }
        }
        Instant cutoff = entry.committedAt().minus(ConversationRecollection.PROMISE_OPEN_FOR);
        try (PreparedStatement prune = connection.prepareStatement("DELETE FROM epicai_minds_promise_history"
                + " WHERE memory_identity=? AND (committed_epoch_second<? OR (committed_epoch_second=? AND committed_nano<?))")) {
            prune.setObject(1, entry.memoryIdentity()); prune.setLong(2, cutoff.getEpochSecond());
            prune.setLong(3, cutoff.getEpochSecond()); prune.setInt(4, cutoff.getNano()); prune.executeUpdate();
        }
    }

    /** At most the two newest genuinely unclosed promises per explicit player; ordinary privacy selection still owns use. */
    static void recall(Connection connection, UUID identity, Set<UUID> asked, Map<Long, ActorMemoryEntry> into) throws SQLException {
        for (UUID player : asked) {
            try (PreparedStatement select = connection.prepareStatement("SELECT " + FIELDS
                    + " FROM epicai_minds_promise_history p WHERE memory_identity=? AND with_player=?"
                    + " AND NOT EXISTS (SELECT 1 FROM epicai_minds_character_memory_receipts r"
                    + " WHERE r.memory_identity=p.memory_identity AND r.source_id=p.settlement_source_id)"
                    + " ORDER BY committed_epoch_second DESC,committed_nano DESC,commit_order DESC LIMIT ?")) {
                select.setObject(1, identity); select.setObject(2, player); select.setInt(3, ConversationRecollection.MAX_SETTLED);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) into.put(rows.getLong("commit_order"), JdbcCharacterMemoryRepository.readEntry(rows));
                }
            }
        }
        // A settling line may already have pruned while its permanent opaque receipt survives.
        // Remove that player's closed candidate rather than fabricate how/when the promise ended.
        var candidates = into.entrySet().stream().filter(row -> row.getValue().counterpart().filter(asked::contains).isPresent()
                && row.getValue().topic().filter(ConversationMemory.PROMISE::equals).isPresent()).toList();
        var closed = new ArrayList<Long>();
        for (int from = 0; from < candidates.size(); from += 128) {
            var batch = candidates.subList(from, Math.min(from + 128, candidates.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
            var receipts = new java.util.HashSet<UUID>();
            try (PreparedStatement query = connection.prepareStatement("SELECT source_id FROM epicai_minds_character_memory_receipts"
                    + " WHERE memory_identity=? AND source_id IN (" + placeholders + ")")) {
                query.setObject(1, identity);
                for (int i = 0; i < batch.size(); i++) query.setObject(i + 2,
                        ConversationRecollection.settledPromiseSourceId(batch.get(i).getValue().source().sourceId()));
                try (ResultSet rows = query.executeQuery()) { while (rows.next()) receipts.add(rows.getObject(1, UUID.class)); }
            }
            for (var row : batch) if (receipts.contains(ConversationRecollection.settledPromiseSourceId(row.getValue().source().sourceId()))) {
                closed.add(row.getKey());
            }
        }
        closed.forEach(into::remove);
    }
}
