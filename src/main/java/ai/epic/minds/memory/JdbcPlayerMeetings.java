package ai.epic.minds.memory;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Atomic first-met receipts and exact positive evidence; only the lifecycle owner can certify coverage. */
final class JdbcPlayerMeetings {
    private JdbcPlayerMeetings() { }

    static MemoryWriteResult write(Connection connection, PlayerMeeting meeting, long order) throws SQLException {
        try (PreparedStatement read = connection.prepareStatement("SELECT 1 FROM epicai_minds_player_meetings"
                + " WHERE memory_identity=? AND player_id=?")) {
            read.setObject(1, meeting.characterId());
            read.setObject(2, meeting.playerId());
            try (ResultSet row = read.executeQuery()) {
                if (row.next()) {
                    return MemoryWriteResult.DUPLICATE;
                }
            }
        }
        if (order == Long.MAX_VALUE) {
            throw new SQLException("Character meeting order exhausted.");
        }
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO epicai_minds_player_meetings"
                + " (memory_identity, player_id, actor_id, published_second, published_nano, commit_order)"
                + " VALUES (?,?,?,?,?,?)")) {
            insert.setObject(1, meeting.characterId());
            insert.setObject(2, meeting.playerId());
            insert.setObject(3, meeting.actorId());
            insert.setLong(4, meeting.publishedAt().getEpochSecond());
            insert.setInt(5, meeting.publishedAt().getNano());
            insert.setLong(6, order);
            insert.executeUpdate();
        }
        return MemoryWriteResult.ACCEPTED;
    }

    /** Names are positive met evidence, never an absence certificate for unnamed contacts. */
    static Optional<Set<UUID>> positivePlayers(Connection connection, UUID character) throws SQLException {
        Set<UUID> players = new LinkedHashSet<>();
        try (PreparedStatement read = connection.prepareStatement("""
                SELECT with_player, summary FROM epicai_minds_character_memories m
                WHERE memory_identity=? AND topic='name' AND with_player IS NOT NULL
                  AND source_kind='PUBLISHED_DIALOGUE_SUMMARY'
                  AND commit_order=(SELECT MAX(n.commit_order) FROM epicai_minds_character_memories n
                      WHERE n.memory_identity=m.memory_identity AND n.with_player=m.with_player
                      AND n.topic='name' AND n.source_kind='PUBLISHED_DIALOGUE_SUMMARY')
                ORDER BY commit_order DESC LIMIT ?
                """)) {
            read.setObject(1, character);
            read.setInt(2, CharacterMemoryRepository.PEOPLE + 1);
            try (ResultSet row = read.executeQuery()) {
                while (row.next()) {
                    if (NameKey.id(row.getString("summary")).isEmpty()
                            || !add(players, row.getObject("with_player", UUID.class))) {
                        return Optional.empty();
                    }
                }
            }
        }
        try (PreparedStatement read = connection.prepareStatement("SELECT player_id FROM epicai_minds_player_meetings"
                + " WHERE memory_identity=? ORDER BY commit_order DESC LIMIT ?")) {
            read.setObject(1, character);
            read.setInt(2, CharacterMemoryRepository.PEOPLE + 1);
            try (ResultSet row = read.executeQuery()) {
                while (row.next()) {
                    if (!add(players, row.getObject(1, UUID.class))) {
                        return Optional.empty();
                    }
                }
            }
        }
        return Optional.of(Set.copyOf(players));
    }

    private static boolean add(Set<UUID> into, UUID player) {
        if (player == null) {
            return false;
        }
        into.add(player);
        return into.size() <= CharacterMemoryRepository.PEOPLE;
    }

    /** Hidden metadata reaches central recall solely to preserve recognition for the speaking player. */
    static void recall(Connection connection, UUID character, Set<UUID> asked, Map<Long, ActorMemoryEntry> into)
            throws SQLException {
        try (PreparedStatement read = connection.prepareStatement("SELECT * FROM epicai_minds_player_meetings"
                + " WHERE memory_identity=? AND player_id=?")) {
            for (UUID player : asked) {
                read.setObject(1, character);
                read.setObject(2, player);
                try (ResultSet row = read.executeQuery()) {
                    if (row.next()) {
                        Instant at = Instant.ofEpochSecond(row.getLong("published_second"), row.getInt("published_nano"));
                        UUID source = UUID.nameUUIDFromBytes(("epicai-minds/met/" + character + "/" + player)
                                .getBytes(StandardCharsets.UTF_8));
                        into.put(row.getLong("commit_order"), new ActorMemoryEntry(row.getObject("actor_id", UUID.class),
                                character, new ActorMemorySource(source, ActorMemorySource.Kind.OBSERVED_EVENT, at),
                                "A player has spoken with me before.", at, Optional.of(player), Optional.of(PlayerMeeting.TOPIC), false, java.util.Optional.empty()));
                    }
                }
            }
        }
    }
}
