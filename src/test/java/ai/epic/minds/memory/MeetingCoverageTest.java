package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class MeetingCoverageTest {
    @Test
    void admittedLinesBlockAbsenceUntilEachExactPublicationIsDurablyAcknowledged() {
        Instant now = Instant.EPOCH;
        MeetingCoverage coverage = new MeetingCoverage(3, Clock.fixed(now, ZoneOffset.UTC));
        UUID character = UUID.randomUUID(), first = UUID.randomUUID(), second = UUID.randomUUID();
        coverage.begin(character, first);
        coverage.begin(character, second);
        assertFalse(coverage.complete(character, now));
        coverage.resolved(character, first, true);
        assertFalse(coverage.complete(character, now));
        coverage.resolved(character, second, true);
        assertTrue(coverage.complete(character, now));
        coverage.begin(character, UUID.randomUUID());
        coverage.incomplete(character); // heard line, failed reply/permission/storage
        coverage.resolved(character, second, true);
        assertFalse(coverage.complete(character, now));
    }

    @Test
    void untrackedOrDuplicateAdmissionCannotInventCoverageOrConsumeCapacityTwice() {
        MeetingCoverage coverage = new MeetingCoverage(1, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        UUID character = UUID.randomUUID(), publication = UUID.randomUUID();
        coverage.begin(character, publication);
        coverage.begin(character, publication);
        coverage.resolved(character, publication, true);
        assertTrue(coverage.complete(character, Instant.EPOCH));
        coverage.resolved(character, UUID.randomUUID(), true);
        assertFalse(coverage.complete(character, Instant.EPOCH));
    }

    @Test
    void pendingBoundOverflowRemainsUnknownWithoutRetainingUnboundedIds() {
        MeetingCoverage coverage = new MeetingCoverage(1, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        UUID first = UUID.randomUUID(), publication = UUID.randomUUID();
        coverage.begin(first, publication);
        coverage.begin(UUID.randomUUID(), UUID.randomUUID());
        coverage.resolved(first, publication, true);
        assertFalse(coverage.complete(first, Instant.EPOCH));
    }

    @Test
    void legacyFutureFailureAndBoundOverflowAreUnknown() {
        Instant now = Instant.parse("2026-11-17T08:00:00Z");
        MeetingCoverage coverage = new MeetingCoverage(1, Clock.fixed(now, ZoneOffset.UTC));
        UUID character = UUID.randomUUID();
        assertFalse(coverage.complete(character, now.minusNanos(1)));
        assertFalse(coverage.complete(character, now.plusNanos(1)));
        assertTrue(coverage.complete(character, now));
        coverage.incomplete(character);
        assertFalse(coverage.complete(character, now));
        UUID other = UUID.randomUUID();
        assertTrue(coverage.complete(other, now));
        coverage.incomplete(other);
        assertFalse(coverage.complete(UUID.randomUUID(), now));
    }
}
