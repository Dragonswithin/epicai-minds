package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * The bounds {@link CachePrewarm} keeps on a cache pre-warm when a talk is opened: one in flight at a
 * time, {@code dialogue.prewarm-per-hour} in any sixty minutes, a failed send counted as nothing,
 * and one word-free log line for each attempt; and the parsing of its two settings.
 */
final class CachePrewarmTest {
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final List<String> logged = new ArrayList<>();
    private Instant now = Instant.parse("2026-12-07T12:00:00Z");
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };

    @Test
    void oneIsInFlightAtATimeAndTheHourIsBounded() {
        CachePrewarm prewarm = new CachePrewarm(new CachePrewarmSettings(true, 2), clock, logged::add);
        CompletableFuture<Void> first = new CompletableFuture<>();

        assertTrue(prewarm.attempt(player, actor, () -> first));
        assertFalse(prewarm.attempt(player, actor, CompletableFuture::new), "another is still being written");
        first.complete(null);
        assertTrue(prewarm.attempt(player, actor, () -> CompletableFuture.completedFuture(null)));
        assertFalse(prewarm.attempt(player, actor, () -> CompletableFuture.completedFuture(null)), "two in the hour");
        assertFalse(prewarm.attempt(player, actor, () -> CompletableFuture.completedFuture(null)));
        now = now.plus(Duration.ofMinutes(61));
        assertTrue(prewarm.attempt(player, actor, () -> CompletableFuture.completedFuture(null)), "the hour has passed");

        assertEquals(List.of("sent", "skipped code=in_flight", "sent", "skipped code=hourly_limit", "sent"),
                logged.stream().map(line -> line.substring("Cache prewarm: outcome=".length(), line.indexOf(" player=")))
                        .toList(), "an hourly-limit skip is reported once in ten minutes");
        assertTrue(logged.getFirst().endsWith(" player=" + player + " actor=" + actor));
    }

    @Test
    void aSendThatCannotBeMadeCountsForNothing() {
        CachePrewarm prewarm = new CachePrewarm(new CachePrewarmSettings(true, 1), clock, logged::add);

        assertFalse(prewarm.attempt(player, actor, () -> { throw new IllegalStateException("no resident"); }));
        assertTrue(prewarm.attempt(player, actor, () -> CompletableFuture.completedFuture(null)),
                "a failed send takes no place in the hour");
        assertTrue(logged.getFirst().contains("outcome=skipped code=unavailable"));
    }

    @Test
    void itIsOffByDefaultAndItsSettingsAreChecked() {
        MemoryConfiguration config = new MemoryConfiguration();
        assertEquals(new CachePrewarmSettings(false, 60), CachePrewarmSettings.from(config));
        assertFalse(new CachePrewarm(CachePrewarmSettings.OFF, clock, logged::add).enabled());

        config.set("dialogue.prewarm-cache", true);
        config.set("dialogue.prewarm-per-hour", 120);
        assertEquals(new CachePrewarmSettings(true, 120), CachePrewarmSettings.from(config));
        config.set("dialogue.prewarm-per-hour", 0);
        assertThrows(IllegalArgumentException.class, () -> CachePrewarmSettings.from(config));
        config.set("dialogue.prewarm-per-hour", 60);
        config.set("dialogue.prewarm-cache", "yes");
        assertThrows(IllegalArgumentException.class, () -> CachePrewarmSettings.from(config));
    }
}
