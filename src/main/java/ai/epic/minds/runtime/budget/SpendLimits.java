package ai.epic.minds.runtime.budget;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates the {@code budget} configuration section: the spend and rate caps on everything sent to a model.
 *
 * <p>Each of the server, a player and an actor has a monthly and a daily cap in US dollars and a
 * cap on provider requests per minute. {@link SpendLedger} enforces them and {@link InferenceBudget}
 * prices requests against them. Parsed once on enable without database or provider access.
 * Defaults, ranges and units are documented beside the keys in
 * {@code src/main/resources/config.yml}; the defaults divide a monthly allowance across budget windows.
 *
 * @param server caps on everything this plugin sends
 * @param player caps on one player
 * @param actor caps on one Core actor
 * @param logUsage whether each provider request logs its tokens, time and cost
 */
public record SpendLimits(Limit server, Limit player, Limit actor, boolean logUsage) {
    private static final long NANO_USD_PER_USD = 1_000_000_000L;

    public SpendLimits {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(actor, "actor");
    }

    /**
     * One scope's caps.
     *
     * @param monthlyNanoUsd most spent in one UTC calendar month, in nano-USD
     * @param dailyNanoUsd most spent in one UTC day, in nano-USD, no more than the monthly cap
     * @param requestsPerMinute most provider requests admitted in any sixty seconds, 1..6000
     */
    public record Limit(long monthlyNanoUsd, long dailyNanoUsd, int requestsPerMinute) {
        public Limit {
            if (monthlyNanoUsd < 1 || dailyNanoUsd < 1 || dailyNanoUsd > monthlyNanoUsd
                    || requestsPerMinute < 1 || requestsPerMinute > 6000) {
                throw new IllegalArgumentException("A spend limit needs positive caps, a daily cap within the "
                        + "monthly cap, and 1..6000 requests per minute.");
            }
        }

        /** A limit stated in US dollars. */
        public static Limit ofUsd(double monthlyUsd, double dailyUsd, int requestsPerMinute) {
            return new Limit(nano(monthlyUsd), nano(dailyUsd), requestsPerMinute);
        }
    }

    /** Caps no real workload reaches, for callers that meter nothing. */
    public static SpendLimits unlimited() {
        Limit open = new Limit(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4, 6000);
        return new SpendLimits(open, open, open, false);
    }

    /** The caps for one scope. */
    public Limit limit(SpendTotal.Scope scope) {
        return switch (scope) {
            case SERVER -> server;
            case PLAYER -> player;
            case ACTOR -> actor;
        };
    }

    /** Reads {@code budget}; a missing key takes its documented default. */
    public static SpendLimits from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object logUsage = config.get("budget.log-usage", true);
        if (!(logUsage instanceof Boolean log)) {
            throw new IllegalArgumentException("budget.log-usage must be true or false.");
        }
        return new SpendLimits(limit(config, "server", 200.0, 15.0, 60), limit(config, "player", 25.0, 3.0, 12),
                limit(config, "actor", 15.0, 2.0, 12), log);
    }

    private static Limit limit(ConfigurationSection config, String scope, double monthly, double daily, int perMinute) {
        String section = "budget." + scope + ".";
        try {
            Object rate = config.get(section + "requests-per-minute", perMinute);
            if (!(rate instanceof Integer requests)) {
                throw new IllegalArgumentException("not an integer");
            }
            return Limit.ofUsd(usd(config, section + "monthly-usd", monthly), usd(config, section + "daily-usd", daily),
                    requests);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("budget." + scope + " needs monthly-usd and daily-usd of 0.01..100000 "
                    + "(daily no more than monthly) and requests-per-minute of 1..6000.");
        }
    }

    private static double usd(ConfigurationSection config, String path, double fallback) {
        if (!(config.get(path, fallback) instanceof Number number)) {
            throw new IllegalArgumentException("not a number");
        }
        return number.doubleValue();
    }

    private static long nano(double usd) {
        if (!Double.isFinite(usd) || usd < 0.01 || usd > 100_000) {
            throw new IllegalArgumentException("outside 0.01..100000");
        }
        return Math.round(usd * NANO_USD_PER_USD);
    }
}
