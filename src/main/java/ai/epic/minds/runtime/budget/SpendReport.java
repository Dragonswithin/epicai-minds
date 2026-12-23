package ai.epic.minds.runtime.budget;

import static ai.epic.minds.runtime.budget.SpendRefusal.dollars;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What has been spent against the caps at one moment: the server, one named player, the largest
 * spenders of the month and the pacing figures.
 *
 * <p>{@link InferenceBudget#report} fills it from its ledger without changing or logging anything.
 * {@link #lines} words it for {@code /minds usage}, and the AI tools' {@code spend} operation gives
 * the same figures as numbers, so the two cannot disagree. Periods are UTC days and calendar
 * months; amounts are nano-USD. It names players and actors by UUID only.
 *
 * @param at when the figures were read
 * @param server everything this plugin sent
 * @param player the named player, when one was asked for
 * @param topPlayers the players who spent most this month, largest first
 * @param topActors the residents' Core actors that spent most this month, largest first
 * @param pacing the month's pacing; empty while {@code budget.pacing.enabled} is false
 */
public record SpendReport(Instant at, Account server, Optional<Account> player, List<Account> topPlayers,
                          List<Account> topActors, Optional<Pace> pacing) {
    public SpendReport {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(player, "player");
        topPlayers = List.copyOf(topPlayers);
        topActors = List.copyOf(topActors);
        Objects.requireNonNull(pacing, "pacing");
    }

    /**
     * One scope's spend beside its caps.
     *
     * @param id the player or actor, or {@link SpendTotal#SERVER_ID}
     * @param requestsLastMinute requests admitted in the last sixty seconds, which the rate cap counts
     */
    public record Account(UUID id, SpendLimits.Limit limit, SpendLedger.Usage usage, int requestsLastMinute) {
        public Account {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(limit, "limit");
            Objects.requireNonNull(usage, "usage");
        }

        private String line(String label) {
            return label + ": $" + dollars(usage.spentDayNanoUsd(), 4) + " of $" + dollars(limit.dailyNanoUsd(), 2)
                    + " today (" + usage.requestsDay() + " requests), $" + dollars(usage.spentMonthNanoUsd(), 4) + " of $"
                    + dollars(limit.monthlyNanoUsd(), 2) + " this month (" + usage.requestsMonth() + " requests)";
        }
    }

    /**
     * Where the month's pacing stands ({@link SpendPacing}).
     *
     * @param budgetNanoUsd the month's budget less what is set aside for offline evaluations
     * @param spentMonthNanoUsd spent this month, today included
     * @param spentTodayNanoUsd spent today
     * @param allowanceNanoUsd what today may cost
     * @param pace today's spend against the share of the allowance the hours gone justify; above 1 is
     *     ahead, and infinite when something was spent on a day that allows nothing
     * @param step how far the server is stepped down, 0 to {@link SpendPacing#REFUSE}
     * @param activePlayers players with a dialogue turn in the last {@code active-minutes}
     * @param projectedMonthNanoUsd the month's end at today's rate so far, or at the allowance when
     *     today has spent nothing yet
     */
    public record Pace(long budgetNanoUsd, long spentMonthNanoUsd, long spentTodayNanoUsd, long allowanceNanoUsd,
                       double pace, int step, int activePlayers, long projectedMonthNanoUsd) {
        /** What is left of the month's budget, never below zero. */
        public long leftNanoUsd() {
            return Math.max(0, budgetNanoUsd - spentMonthNanoUsd);
        }

        private String line() {
            return "Pacing: $" + dollars(leftNanoUsd(), 2) + " of $" + dollars(budgetNanoUsd, 2)
                    + " left this month; today $" + dollars(spentTodayNanoUsd, 4) + " of $"
                    + dollars(allowanceNanoUsd, 2) + " allowed, pace " + String.format(Locale.ROOT, "%.2f", pace)
                    + ", step " + step + " of " + SpendPacing.REFUSE + ", " + activePlayers
                    + " active; projected month end $" + dollars(projectedMonthNanoUsd, 2);
        }
    }

    /** The report as plain operator lines: the server, the named player, the largest spenders, the pacing. */
    public List<String> lines() {
        List<String> lines = new ArrayList<>();
        lines.add(server.line("Server"));
        player.ifPresent(named -> lines.add(named.line("Player " + named.id())));
        topPlayers.forEach(top -> lines.add(top.line("Top player " + top.id())));
        topActors.forEach(top -> lines.add(top.line("Top actor " + top.id())));
        lines.add(pacing.map(Pace::line).orElse("Pacing: off (budget.pacing.enabled); only the hard caps apply"));
        return lines;
    }
}
