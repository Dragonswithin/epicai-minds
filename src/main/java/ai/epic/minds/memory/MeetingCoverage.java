package ai.epic.minds.memory;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;

/** Bounded, conservative publication coverage; never reconstructs a missing historical encounter. */
final class MeetingCoverage {
    private final int capacity;
    private final Clock clock;
    private final Instant started;
    private final Set<UUID> incomplete = new HashSet<>();
    private final Map<UUID, Set<UUID>> pending = new HashMap<>();
    private int pendingCount;
    private boolean overflow;

    MeetingCoverage(int capacity, Clock clock) {
        this.capacity = capacity;
        this.clock = clock;
        this.started = clock.instant();
    }

    synchronized void begin(UUID character, UUID publication) {
        if (overflow || incomplete.contains(character) || pending.getOrDefault(character, Set.of()).contains(publication)) {
            return;
        }
        if (pendingCount >= capacity) {
            overflow = true;
            return;
        }
        if (pending.computeIfAbsent(character, ignored -> new HashSet<>()).add(publication)) {
            pendingCount++;
        }
    }

    synchronized void resolved(UUID character, UUID publication, boolean acknowledged) {
        if (!acknowledged) {
            incomplete(character);
            return;
        }
        Set<UUID> publications = pending.get(character);
        if (publications != null && publications.remove(publication)) {
            pendingCount--;
            if (publications.isEmpty()) pending.remove(character);
        } else {
            incomplete(character); // A write outside tracked admission cannot certify complete coverage.
        }
    }

    synchronized void incomplete(UUID character) {
        Set<UUID> publications = pending.remove(character);
        if (publications != null) pendingCount -= publications.size();
        if (incomplete.size() < capacity || incomplete.contains(character)) {
            incomplete.add(character);
        } else {
            overflow = true;
        }
    }

    synchronized boolean complete(UUID character, Instant created) {
        return !overflow && !pending.containsKey(character) && !incomplete.contains(character) && !created.isBefore(started)
                && !created.isAfter(clock.instant());
    }
}
