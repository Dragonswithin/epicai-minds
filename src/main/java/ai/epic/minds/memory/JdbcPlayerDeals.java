package ai.epic.minds.memory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Deduplicates physical operations under the memory owner's transaction and character lock.
 * A matching owner receipt may refine a retained generic gift with its handover. Replaying a
 * pruned gift cannot restore it, and two different handovers cannot replace each other.
 */
final class JdbcPlayerDeals {
    private JdbcPlayerDeals() { }

    static MemoryWriteResult write(Connection connection, PlayerDealRecord deal, long order, int retain)
            throws SQLException {
        String fingerprint = fingerprint(deal);
        try (PreparedStatement read = connection.prepareStatement("SELECT payload_sha256 FROM"
                + " epicai_minds_player_deal_receipts WHERE memory_identity = ? AND transaction_id = ?")) {
            read.setObject(1, deal.memoryIdentity());
            read.setObject(2, deal.transactionId());
            try (ResultSet row = read.executeQuery()) {
                if (row.next()) {
                    if (!fingerprint.equals(row.getString(1))) { return MemoryWriteResult.SOURCE_CONFLICT; }
                    if (deal.giftHandover() != PlayerDealRecord.GiftHandover.UNSPECIFIED) {
                        return refineGift(connection, deal);
                    }
                    if (deal.confirmedVillageStore()) {
                        // Core may publish first. Refine only the retained matching operation under its character lock.
                        try (PreparedStatement refine = connection.prepareStatement("UPDATE epicai_minds_player_deals"
                                + " SET summary = ? WHERE memory_identity = ? AND transaction_id = ? AND summary <> ?")) {
                            refine.setString(1, deal.summary());
                            refine.setObject(2, deal.memoryIdentity());
                            refine.setObject(3, deal.transactionId());
                            refine.setString(4, deal.summary());
                            refine.executeUpdate();
                        }
                    }
                    return MemoryWriteResult.DUPLICATE;
                }
            }
        }
        if (order == Long.MAX_VALUE) {
            throw new SQLException("Character completed-deal order is exhausted.");
        }
        try (PreparedStatement receipt = connection.prepareStatement("INSERT INTO epicai_minds_player_deal_receipts"
                + " (memory_identity, transaction_id, payload_sha256) VALUES (?, ?, ?)")) {
            receipt.setObject(1, deal.memoryIdentity());
            receipt.setObject(2, deal.transactionId());
            receipt.setString(3, fingerprint);
            receipt.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO epicai_minds_player_deals"
                + " (memory_identity, transaction_id, actor_id, player_id, completed_second, completed_nano,"
                + " gave, got, summary, commit_order) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setObject(1, deal.memoryIdentity());
            insert.setObject(2, deal.transactionId());
            insert.setObject(3, deal.actorId());
            insert.setObject(4, deal.playerId());
            insert.setLong(5, deal.completedAt().getEpochSecond());
            insert.setInt(6, deal.completedAt().getNano());
            insert.setString(7, encode(deal.gave()));
            insert.setString(8, encode(deal.got()));
            insert.setString(9, deal.summary());
            insert.setLong(10, order);
            insert.executeUpdate();
        }
        // Each player's deals have their own retention; other prose/body events cannot evict them.
        try (PreparedStatement prune = connection.prepareStatement("DELETE FROM epicai_minds_player_deals"
                + " WHERE memory_identity = ? AND player_id = ? AND transaction_id NOT IN"
                + " (SELECT transaction_id FROM epicai_minds_player_deals WHERE memory_identity = ?"
                + " AND player_id = ? ORDER BY commit_order DESC LIMIT ?)")) {
            prune.setObject(1, deal.memoryIdentity());
            prune.setObject(2, deal.playerId());
            prune.setObject(3, deal.memoryIdentity());
            prune.setObject(4, deal.playerId());
            prune.setInt(5, retain);
            prune.executeUpdate();
        }
        try (PreparedStatement prune = connection.prepareStatement("DELETE FROM epicai_minds_player_deals"
                + " WHERE memory_identity = ? AND player_id NOT IN (SELECT player_id FROM epicai_minds_player_deals"
                + " WHERE memory_identity = ? GROUP BY player_id ORDER BY MAX(commit_order) DESC LIMIT ?)")) {
            prune.setObject(1, deal.memoryIdentity());
            prune.setObject(2, deal.memoryIdentity());
            prune.setInt(3, CharacterMemoryRepository.PEOPLE);
            prune.executeUpdate();
        }
        return MemoryWriteResult.ACCEPTED;
    }

    private static MemoryWriteResult refineGift(Connection connection, PlayerDealRecord deal) throws SQLException {
        try (PreparedStatement read = connection.prepareStatement("SELECT summary FROM epicai_minds_player_deals"
                + " WHERE memory_identity = ? AND transaction_id = ?")) {
            read.setObject(1, deal.memoryIdentity());
            read.setObject(2, deal.transactionId());
            try (ResultSet row = read.executeQuery()) {
                if (!row.next() || deal.summary().equals(row.getString(1))) { return MemoryWriteResult.DUPLICATE; }
                String previous = row.getString(1);
                if (!PlayerDealRecord.giftSummary(deal.got(), PlayerDealRecord.GiftHandover.UNSPECIFIED).equals(previous)) {
                    return MemoryWriteResult.SOURCE_CONFLICT;
                }
            }
        }
        try (PreparedStatement update = connection.prepareStatement("UPDATE epicai_minds_player_deals SET summary = ?"
                + " WHERE memory_identity = ? AND transaction_id = ?")) {
            update.setString(1, deal.summary());
            update.setObject(2, deal.memoryIdentity());
            update.setObject(3, deal.transactionId());
            update.executeUpdate();
        }
        return MemoryWriteResult.DUPLICATE;
    }

    /** At most 128 facts total; named counterparts first, newest committed facts within each group. */
    static void recall(Connection connection, UUID character, int limit, Set<UUID> asked,
                       Map<Long, ActorMemoryEntry> into) throws SQLException {
        String priority = asked.isEmpty() ? "" : "CASE WHEN player_id IN ("
                + asked.stream().map(ignored -> "?").collect(Collectors.joining(",")) + ") THEN 0 ELSE 1 END, ";
        try (PreparedStatement read = connection.prepareStatement("SELECT * FROM epicai_minds_player_deals"
                + " WHERE memory_identity = ? ORDER BY " + priority + "commit_order DESC LIMIT ?")) {
            int at = 0;
            read.setObject(++at, character);
            for (UUID player : asked) {
                read.setObject(++at, player);
            }
            read.setInt(++at, Math.min(CharacterMemoryRepository.MAX_DEALS_RECALLED, limit * (1 + asked.size())));
            try (ResultSet row = read.executeQuery()) {
                while (row.next()) {
                    try {
                        PlayerDealRecord deal = new PlayerDealRecord(row.getObject("transaction_id", UUID.class),
                                row.getObject("actor_id", UUID.class), character, row.getObject("player_id", UUID.class),
                                Instant.ofEpochSecond(row.getLong("completed_second"), row.getInt("completed_nano")),
                                decode(row.getString("gave")), decode(row.getString("got")), row.getString("summary"));
                        into.put(row.getLong("commit_order"), deal.asMemory());
                    } catch (RuntimeException failure) {
                        throw new SQLException("Invalid stored completed-deal facts.", failure);
                    }
                }
            }
        }
    }

    private static String encode(List<PlayerDealRecord.Item> items) {
        return items.stream().map(item -> item.key() + "=" + item.amount()).collect(Collectors.joining("\n"));
    }

    private static List<PlayerDealRecord.Item> decode(String encoded) {
        List<PlayerDealRecord.Item> items = new ArrayList<>();
        if (!encoded.isEmpty()) {
            for (String line : encoded.split("\n", -1)) {
                int split = line.lastIndexOf('=');
                items.add(new PlayerDealRecord.Item(line.substring(0, split), Integer.parseInt(line.substring(split + 1))));
            }
        }
        return items;
    }

    private static String fingerprint(PlayerDealRecord deal) {
        // Actor rebind and prose wording are provenance, not physical transaction identity.
        String facts = deal.memoryIdentity() + "\n" + deal.transactionId() + "\n" + deal.playerId() + "\n"
                + deal.completedAt() + "\n" + encode(deal.gave()) + "\n/\n" + encode(deal.got());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(facts.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
