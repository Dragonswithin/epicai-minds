package ai.epic.minds.memory;

import java.sql.SQLException;
import java.util.*;

/** Exact fold participation metadata; absent legacy evidence never becomes a timestamp inference. */
final class FoldSourceCoverage {
    private static final int MAX_SOURCES = ActorMemoryEntry.MAX_FOLDED_SOURCES;
    private FoldSourceCoverage() { }

    static String encode(Optional<Set<UUID>> sources) {
        return sources.map(values -> values.stream().map(UUID::toString).sorted()
                .collect(java.util.stream.Collectors.joining(","))).orElse(null);
    }

    static Optional<Set<UUID>> decode(String stored) throws SQLException {
        if (stored == null) return Optional.empty();
        try {
            if (stored.length() > MAX_SOURCES * 37 || stored.isEmpty()) throw new IllegalArgumentException();
            String[] parts = stored.split(",", -1);
            if (parts.length > MAX_SOURCES) throw new IllegalArgumentException();
            Set<UUID> sources = new HashSet<>();
            for (String part : parts) {
                UUID source = UUID.fromString(part);
                if (!source.toString().equals(part) || !sources.add(source)) throw new IllegalArgumentException();
            }
            return Optional.of(Set.copyOf(sources));
        } catch (IllegalArgumentException invalid) {
            throw new SQLException("Invalid exact fold participation evidence.", invalid);
        }
    }
}
