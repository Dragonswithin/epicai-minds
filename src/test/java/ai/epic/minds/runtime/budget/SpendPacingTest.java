package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link SpendPacing}'s arithmetic: the day's allowance is what is left divided by the days
 * left, with the reserve held and then released over the last days and evaluations set aside; the
 * pace is the day's spend against the hours gone; the server's steps rise with the pace and end in
 * refusal once the allowance is spent; and a player past an equal share of the allowance is slowed
 * and then refused alone. Pure; no ledger, clock or server runs.
 */
final class SpendPacingTest {
    private static final long USD = 1_000_000_000L;
    private static final SpendPacing.Settings ON = new SpendPacing.Settings(true, 200 * USD, 0, 10, 3, 15,
            new double[]{1.2, 1.4, 1.6, 1.8});

    @Test
    void theAllowanceIsWhatIsLeftOverTheDaysLeftWithTheReserveHeldThenReleased() {
        assertEquals(6 * USD, SpendPacing.allowance(ON, 0, LocalDate.of(2026, 11, 1)), "(200 - 20) / 30");
        assertEquals(10 * USD, SpendPacing.allowance(ON, 20 * USD, LocalDate.of(2026, 11, 15)),
                "a quiet first half leaves 180 - 20 over 16 days");
        assertEquals((200 - 194) * USD, SpendPacing.allowance(ON, 194 * USD, LocalDate.of(2026, 11, 30)),
                "the last day may spend all that is left, the reserve released");
        long dayBeforeLast = SpendPacing.allowance(ON, 150 * USD, LocalDate.of(2026, 11, 29));
        assertEquals((50 * USD - 20 * USD * 1 / 3) / 2, dayBeforeLast, "a third of the reserve still held, two days left");
        assertEquals(0, SpendPacing.allowance(ON, 250 * USD, LocalDate.of(2026, 11, 10)), "never below zero");
        SpendPacing.Settings evaluations = new SpendPacing.Settings(true, 200 * USD, 20 * USD, 0, 3, 15,
                new double[]{1.2, 1.4, 1.6, 1.8});
        assertEquals(6 * USD, SpendPacing.allowance(evaluations, 0, LocalDate.of(2026, 11, 1)),
                "what is set aside for evaluations is not paced");
    }

    @Test
    void thePaceRisesThroughTheStepsAndTheSpentAllowanceRefuses() {
        Instant noon = Instant.parse("2026-11-15T12:00:00Z");
        long allowance = 6 * USD;
        assertEquals(1.0, SpendPacing.pace(3 * USD, allowance, noon), 1e-9, "half spent at half the day");
        assertEquals(0, SpendPacing.serverStep(ON, 3 * USD, allowance, 1.0));
        assertEquals(1, SpendPacing.serverStep(ON, 0, allowance, 1.25));
        assertEquals(3, SpendPacing.serverStep(ON, 0, allowance, 1.65));
        assertEquals(4, SpendPacing.serverStep(ON, 0, allowance, 3.0));
        assertEquals(SpendPacing.REFUSE, SpendPacing.serverStep(ON, allowance, allowance, 1.0));
        assertTrue(SpendPacing.pace(USD, allowance, Instant.parse("2026-11-15T00:00:30Z")) < 5,
                "the first minutes after midnight count as an hour gone, not a rush");
    }

    @Test
    void anEqualShareSlowsAndThenRefusesOnlyThePlayerPastIt() {
        long allowance = 6 * USD;
        assertEquals(0, SpendPacing.playerStep(0, 5 * USD, allowance, 1), "alone, only the server's pace governs");
        assertEquals(0, SpendPacing.playerStep(0, USD / 2, allowance, 10), "within a tenth share");
        assertEquals(SpendPacing.RATE, SpendPacing.playerStep(0, 7 * USD / 10, allowance, 10), "past one share");
        assertEquals(SpendPacing.REFUSE, SpendPacing.playerStep(0, 13 * USD / 10, allowance, 10), "past two shares");
        assertEquals(SpendPacing.RATE, SpendPacing.playerStep(0, 7 * USD / 10, allowance, 5) + 4,
                "with five active the same spend is within a share");
    }

    @Test
    void settingsHaveDefaultsAndRefuseNonsense() {
        SpendPacing.Settings defaults = SpendPacing.Settings.from(new MemoryConfiguration());
        assertEquals(false, defaults.enabled());
        assertEquals(200 * USD, defaults.monthlyNanoUsd());
        assertEquals(10, defaults.reservePercent());
        MemoryConfiguration falling = new MemoryConfiguration();
        falling.set("budget.pacing.length-pace", 1.3);
        assertThrows(IllegalArgumentException.class, () -> SpendPacing.Settings.from(falling));
    }
}
