package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Verifies the {@code budget} section's defaults, ranges and units in memory, and that the packaged
 * {@code config.yml} states the same defaults the code falls back to.
 */
final class SpendLimitsTest {
    private static final long USD = 1_000_000_000L;

    @Test
    void defaultsDivideTheMonthlyBudgetAmongServerPlayerAndActor() {
        SpendLimits limits = SpendLimits.from(new MemoryConfiguration());

        assertEquals(new SpendLimits.Limit(200 * USD, 15 * USD, 60), limits.server());
        assertEquals(new SpendLimits.Limit(25 * USD, 3 * USD, 12), limits.player());
        assertEquals(new SpendLimits.Limit(15 * USD, 2 * USD, 12), limits.actor());
        assertTrue(limits.logUsage());
        assertEquals(limits.player(), limits.limit(Scope.PLAYER));
        assertEquals(limits.actor(), limits.limit(Scope.ACTOR));
        assertEquals(limits.server(), limits.limit(Scope.SERVER));
    }

    @Test
    void thePackagedConfigurationStatesTheSameDefaults() throws Exception {
        try (InputStreamReader reader = new InputStreamReader(
                SpendLimitsTest.class.getResourceAsStream("/config.yml"), StandardCharsets.UTF_8)) {
            assertEquals(SpendLimits.from(new MemoryConfiguration()), SpendLimits.from(YamlConfiguration.loadConfiguration(reader)));
        }
    }

    @Test
    void readsConfiguredCapsInDollarsAndWholeNumbersOfDollarsToo() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("budget.player.monthly-usd", 5);
        config.set("budget.player.daily-usd", 0.25);
        config.set("budget.player.requests-per-minute", 4);
        config.set("budget.log-usage", false);

        SpendLimits limits = SpendLimits.from(config);

        assertEquals(new SpendLimits.Limit(5 * USD, USD / 4, 4), limits.player());
        assertFalse(limits.logUsage());
    }

    @Test
    void rejectsCapsOutsideTheirRangesNamingTheScope() {
        for (Object[] bad : new Object[][] {{"budget.server.monthly-usd", 0.0}, {"budget.server.monthly-usd", "200"},
                {"budget.player.daily-usd", 26.0}, {"budget.actor.requests-per-minute", 0},
                {"budget.actor.requests-per-minute", 6001}, {"budget.actor.requests-per-minute", 2.5},
                {"budget.player.monthly-usd", 100_001.0}, {"budget.player.daily-usd", Double.NaN}}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set((String) bad[0], bad[1]);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> SpendLimits.from(config));
            assertTrue(failure.getMessage().startsWith(((String) bad[0]).substring(0, ((String) bad[0]).lastIndexOf('.'))),
                    failure.getMessage());
        }
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("budget.log-usage", "yes");
        assertThrows(IllegalArgumentException.class, () -> SpendLimits.from(config));
    }

    @Test
    void unlimitedCapsAdmitAnyRealWorkload() {
        SpendLimits open = SpendLimits.unlimited();
        assertTrue(open.server().monthlyNanoUsd() > 1_000_000 * USD);
        assertFalse(open.logUsage());
    }
}
