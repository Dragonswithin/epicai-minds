package ai.epic.minds.runtime.budget;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Paces model spend to the month, so the month's budget lasts to its last day however busy the
 * server is (roadmap item 25; "adjust usage dynamically based on player activity
 * so we don't run out of tokens before the end of the month"). Pure arithmetic over figures
 * {@link InferenceBudget} reads from its {@link SpendLedger}; it holds no state.
 *
 * <p>Each UTC day's allowance is what is left of the month's budget divided by the days left,
 * today included ({@link #allowance}; the maintainer: "What is left divided by days left"), so a quiet day
 * makes the later days richer. A reserve ({@link Settings#reservePercent} of the budget) is held
 * back and released evenly over the month's last {@link Settings#reserveDays} days. The budget is
 * {@link Settings#monthlyNanoUsd} less what is set aside for offline evaluations, which bill the
 * same account but never reach the ledger.
 *
 * <p>The day's pace is what the server has spent today against the share of today's allowance the
 * hours gone would justify ({@link #pace}). As it runs ahead the server steps down in the maintainer's order
 * ("Unasked talk, memory, length, rate, refuse"): step 1 sends no request no player's line asked
 * for, step 2 thins the memory requests, step 3 sends a smaller prompt, step 4 halves each
 * player's rate, and step 5, when the day's allowance is spent, refuses ({@link #serverStep}). The
 * allowance is shared equally among the players active that day (the maintainer: "Equal shares among active
 * players"), so a player past their share is slowed first, alone, and one past twice their share
 * is refused, while the others go on ({@link #playerStep}). The hard caps of {@link SpendLimits}
 * stay as the backstop under all of it.
 */
public final class SpendPacing {
    /** The step at which no request no player's line asked for is sent. */
    public static final int UNASKED = 1;
    /** The step at which memory requests are thinned. */
    public static final int MEMORY = 2;
    /** The step at which a dialogue prompt is made smaller. */
    public static final int LENGTH = 3;
    /** The step at which each player's rate is halved. */
    public static final int RATE = 4;
    /** The step at which requests are refused. */
    public static final int REFUSE = 5;
    private static final long NANO_USD_PER_USD = 1_000_000_000L;
    private static final double SECONDS_PER_DAY = 86_400.0;
    /** The least share of the day counted as gone, so the first minutes after midnight do not read as a rush. */
    private static final double LEAST_DAY_SHARE = 1.0 / 24.0;

    private SpendPacing() {
    }

    /**
     * {@code budget.pacing}: whether pacing is on and its figures. Every one has a default; units
     * and ranges are documented beside the keys in {@code src/main/resources/config.yml}.
     *
     * @param enabled whether spend is paced at all; off, only the hard caps apply
     * @param monthlyNanoUsd the month's budget, in nano-USD
     * @param evaluationNanoUsd set aside each month for offline evaluations, which the ledger never sees
     * @param reservePercent the share of the budget held back for the month's last days, 0..50
     * @param reserveDays over how many last days the reserve is released, 1..10
     * @param activeMinutes how long after a player's last line they count as active, 1..240
     * @param stepPaces the pace at which each of steps 1 to 4 begins, rising, each above 1
     */
    public record Settings(boolean enabled, long monthlyNanoUsd, long evaluationNanoUsd, int reservePercent,
                           int reserveDays, int activeMinutes, double[] stepPaces) {
        /** Pacing off. */
        public static final Settings OFF = new Settings(false, 200 * NANO_USD_PER_USD, 0, 10, 3, 15,
                new double[]{1.2, 1.4, 1.6, 1.8});

        public Settings {
            stepPaces = Objects.requireNonNull(stepPaces, "stepPaces").clone();
            if (monthlyNanoUsd < 1 || evaluationNanoUsd < 0 || evaluationNanoUsd >= monthlyNanoUsd
                    || reservePercent < 0 || reservePercent > 50 || reserveDays < 1 || reserveDays > 10
                    || activeMinutes < 1 || activeMinutes > 240 || stepPaces.length != 4) {
                throw new IllegalArgumentException("budget.pacing needs a positive monthly-usd above evaluation-usd, "
                        + "reserve-percent 0..50, reserve-days 1..10, active-minutes 1..240 and four step paces.");
            }
            for (int index = 0; index < stepPaces.length; index++) {
                if (!(stepPaces[index] > 1.0) || (index > 0 && !(stepPaces[index] > stepPaces[index - 1]))) {
                    throw new IllegalArgumentException("budget.pacing step paces must rise, each above 1.");
                }
            }
        }

        /** Reads {@code budget.pacing}; a missing key takes its documented default. */
        public static Settings from(ConfigurationSection config) {
            Objects.requireNonNull(config, "config");
            Object enabled = config.get("budget.pacing.enabled", false);
            if (!(enabled instanceof Boolean on)) {
                throw new IllegalArgumentException("budget.pacing.enabled must be true or false.");
            }
            double[] paces = {
                number(config, "unasked-pace", 1.2), number(config, "memory-pace", 1.4),
                number(config, "length-pace", 1.6), number(config, "rate-pace", 1.8)};
            return new Settings(on, nano(number(config, "monthly-usd", 200.0)),
                    Math.round(number(config, "evaluation-usd", 0.0) * NANO_USD_PER_USD),
                    (int) number(config, "reserve-percent", 10), (int) number(config, "reserve-days", 3),
                    (int) number(config, "active-minutes", 15), paces);
        }

        private static double number(ConfigurationSection config, String key, double fallback) {
            if (!(config.get("budget.pacing." + key, fallback) instanceof Number value)
                    || !Double.isFinite(value.doubleValue())) {
                throw new IllegalArgumentException("budget.pacing." + key + " must be a number.");
            }
            return value.doubleValue();
        }

        private static long nano(double usd) {
            if (usd < 0.01 || usd > 100_000) {
                throw new IllegalArgumentException("budget.pacing.monthly-usd must be 0.01..100000.");
            }
            return Math.round(usd * NANO_USD_PER_USD);
        }
    }

    /**
     * Today's allowance: what is left of the month's budget before today, less the reserve still
     * held, divided by the days left, today included; never below zero.
     *
     * @param spentBeforeToday what the server spent this month before today, in nano-USD
     */
    public static long allowance(Settings settings, long spentBeforeToday, LocalDate today) {
        long budget = settings.monthlyNanoUsd() - settings.evaluationNanoUsd();
        int daysLeft = today.lengthOfMonth() - today.getDayOfMonth() + 1;
        long reserve = budget * settings.reservePercent() / 100;
        long held = daysLeft > settings.reserveDays() ? reserve
                : reserve * (daysLeft - 1) / settings.reserveDays();
        return Math.max(0, (budget - spentBeforeToday - held) / daysLeft);
    }

    /** What the server spent today against the share of the allowance the hours gone justify; above 1 is ahead. */
    public static double pace(long spentToday, long allowance, Instant now) {
        if (allowance <= 0) {
            return spentToday > 0 ? Double.POSITIVE_INFINITY : 0;
        }
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        double gone = Math.max(LEAST_DAY_SHARE,
                (now.getEpochSecond() - day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()) / SECONDS_PER_DAY);
        return spentToday / (allowance * gone);
    }

    /** The server's step: 5 once today's allowance is spent, else by how far the pace runs ahead. */
    public static int serverStep(Settings settings, long spentToday, long allowance, double pace) {
        if (spentToday >= allowance) {
            return REFUSE;
        }
        int step = 0;
        for (double begins : settings.stepPaces()) {
            if (pace >= begins) {
                step++;
            }
        }
        return step;
    }

    /**
     * One player's step: the server's, or more for a player past their equal share of today's
     * allowance while others are active too (rate halved past one share, refused past two).
     *
     * @param active how many players are active now, this one included
     */
    public static int playerStep(int serverStep, long playerSpentToday, long allowance, int active) {
        if (active < 2 || allowance <= 0) {
            return serverStep;
        }
        long share = allowance / active;
        if (playerSpentToday >= 2 * share) {
            return REFUSE;
        }
        return playerSpentToday >= share ? Math.max(serverStep, RATE) : serverStep;
    }
}
