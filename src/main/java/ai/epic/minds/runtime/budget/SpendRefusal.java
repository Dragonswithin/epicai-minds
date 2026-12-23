package ai.epic.minds.runtime.budget;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Why the next model request would be refused: the first cap or pacing rule that fails, what it
 * saw, what it allows, and when the passing of time alone lets a request through again.
 *
 * <p>{@link SpendLedger} makes one where a hard cap refuses and {@link InferenceBudget} where a
 * pacing step does, so the code a turn ends with and its explanation come from the same decision.
 * Immutable; it holds figures and configuration keys, never a player's words.
 *
 * @param code the stable code, such as {@code spend_player_day}
 * @param rule the configuration key that sets the limit
 * @param seen what was measured, in words with its unit
 * @param allowed what the rule allows, in words with its unit
 * @param clearsAt the latest moment at which time alone clears this rule; empty when it never does,
 *     because one request may cost more than the whole cap
 */
public record SpendRefusal(String code, String rule, String seen, String allowed, Optional<Instant> clearsAt) {
    private static final double NANO_USD_PER_USD = 1_000_000_000.0;

    public SpendRefusal {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(seen, "seen");
        Objects.requireNonNull(allowed, "allowed");
        Objects.requireNonNull(clearsAt, "clearsAt");
    }

    /** A scope at its cap of requests in any sixty seconds. */
    static SpendRefusal rate(SpendTotal.Scope scope, int lastMinute, int perMinute, Instant clearsAt) {
        return new SpendRefusal(code(scope, "rate"), key(scope) + ".requests-per-minute",
                lastMinute + " requests in the last 60 seconds", perMinute + " requests in any 60 seconds",
                Optional.of(clearsAt));
    }

    /**
     * A scope with no room left under its daily cap in dollars.
     *
     * @param reserved held for requests still running
     * @param estimate the most the refused request could cost
     */
    static SpendRefusal day(SpendTotal.Scope scope, long spent, long reserved, long estimate, long cap, Instant now) {
        return new SpendRefusal(code(scope, "day"), key(scope) + ".daily-usd", spending(spent, reserved, estimate, "today"),
                "$" + dollars(cap, 2) + " a day", estimate > cap ? Optional.empty() : Optional.of(tomorrow(now)));
    }

    /** As {@link #day}, for the calendar month. */
    static SpendRefusal month(SpendTotal.Scope scope, long spent, long reserved, long estimate, long cap, Instant now) {
        return new SpendRefusal(code(scope, "month"), key(scope) + ".monthly-usd",
                spending(spent, reserved, estimate, "this month"), "$" + dollars(cap, 2) + " a month",
                estimate > cap ? Optional.empty()
                        : Optional.of(startOf(day(now).withDayOfMonth(1).plusMonths(1))));
    }

    /** A request no player's line asked for, while spend is stepped down at all ({@link SpendPacing#UNASKED}). */
    static SpendRefusal unasked(SpendReport.Pace server, int step, Instant now) {
        return new SpendRefusal("spend_pace_unasked", "budget.pacing.unasked-pace", pacing(server, step),
                "requests no player's line asked for only at step 0", Optional.of(tomorrow(now)));
    }

    /** A player's request once the day's allowance, or twice the player's share of it, is spent ({@link SpendPacing#REFUSE}). */
    static SpendRefusal tired(SpendReport.Pace server, int step, long playerSpentToday, Instant now) {
        return new SpendRefusal("spend_pace_tired", "budget.pacing",
                pacing(server, step) + "; this player spent $" + dollars(playerSpentToday, 4) + " today",
                "today's allowance for everybody, and for each active player twice an equal share of it",
                Optional.of(tomorrow(now)));
    }

    /** A player past half their requests a minute while each player's rate is halved ({@link SpendPacing#RATE}). */
    static SpendRefusal slowed(SpendReport.Pace server, int step, int lastMinute, int half, Instant clearsAt) {
        return new SpendRefusal("spend_pace_rate", "budget.pacing.rate-pace",
                lastMinute + " requests in the last 60 seconds at " + pacing(server, step),
                half + " requests in any 60 seconds from step " + SpendPacing.RATE, Optional.of(clearsAt));
    }

    private static String spending(long spent, long reserved, long estimate, String period) {
        return "$" + dollars(spent, 4) + " spent " + period + " and $" + dollars(reserved, 4)
                + " held for running requests; the next request may cost up to $" + dollars(estimate, 4);
    }

    private static String pacing(SpendReport.Pace server, int step) {
        return "step " + step + " of " + SpendPacing.REFUSE + ", with $" + dollars(server.spentTodayNanoUsd(), 4)
                + " of today's $" + dollars(server.allowanceNanoUsd(), 2) + " allowance spent and "
                + server.activePlayers() + " active players";
    }

    private static String key(SpendTotal.Scope scope) {
        return "budget." + scope.name().toLowerCase(Locale.ROOT);
    }

    private static String code(SpendTotal.Scope scope, String cap) {
        return "spend_" + scope.name().toLowerCase(Locale.ROOT) + "_" + cap;
    }

    private static LocalDate day(Instant now) {
        return LocalDate.ofInstant(now, ZoneOffset.UTC);
    }

    private static Instant tomorrow(Instant now) {
        return startOf(day(now).plusDays(1));
    }

    private static Instant startOf(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /** An amount in dollars with this many decimals, as every spend line of this package writes it. */
    static String dollars(long nanoUsd, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", nanoUsd / NANO_USD_PER_USD);
    }
}
