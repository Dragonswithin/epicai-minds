package ai.epic.minds.tools;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Writes moments the same way in every answer of this plugin's AI tools: UTC to the second, and
 * ages in whole seconds. A moment that is not known is written as null. Pure.
 */
final class ToolTimes {
    private ToolTimes() {
    }

    /** ISO 8601 in UTC, such as {@code 2026-12-22T09:30:00Z}. */
    static String utc(Instant moment) {
        return moment.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    static String utc(Optional<Instant> moment) {
        return moment.map(ToolTimes::utc).orElse(null);
    }

    /** Whole seconds from then to now; 0 for a moment the clock has not reached. */
    static Long ageSeconds(Instant then, Instant now) {
        return Math.max(0, Duration.between(then, now).toSeconds());
    }

    static Long ageSeconds(Optional<Instant> then, Instant now) {
        return then.map(moment -> ageSeconds(moment, now)).orElse(null);
    }
}
