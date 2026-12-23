package ai.epic.minds.runtime.budget;

import ai.epic.minds.runtime.budget.SpendTotal.Period;
import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * In-memory account of what the server, each player and each actor has spent and reserved, and the
 * decision whether one more model request fits under {@link SpendLimits}.
 *
 * <p>A request is admitted only while, for the player it is made for, the actor it concerns and the
 * server, its worst-case cost fits under both the daily and the monthly cap beside everything
 * already spent and everything still reserved, and that scope has requests left in the last minute. An
 * admitted request holds its estimate until {@link #settle} replaces it with the real cost, so
 * concurrent requests cannot together overshoot a cap. A refusal names the first cap that failed
 * as {@code spend_<scope>_<rate|day|month>}, the player's before the actor's before the server's,
 * and {@link #explain} gives it with the value seen and when it clears ({@link SpendRefusal}).
 *
 * <p>Periods are UTC days and UTC calendar months. A request is charged to the periods current
 * when it settles; reservations carry across a period change. Rate limits count the requests
 * admitted in the sixty seconds before {@code now}, a window that slides with every call: until
 * 2026-11-15 they counted the current clock minute, so on the test server a player limited to three a
 * minute had four admitted in six seconds, two either side of a minute's turn. This class is pure accounting: it reads no clock, prices nothing and
 * stores nothing, and its caller supplies the time on every call. All methods are synchronized.
 * Accounts are kept for scopes active in the current month and dropped when their periods end.
 */
public final class SpendLedger {
    /** The window a rate limit counts admissions in, in milliseconds. */
    static final long WINDOW_MILLIS = 60_000L;
    private final SpendLimits limits;
    private final Map<Key, Account> accounts = new HashMap<>();
    private long day;
    private long month;

    /**
     * Starts from stored totals; rows of other periods than those current at {@code now} are ignored.
     *
     * @param limits the caps to enforce
     * @param stored totals saved before this process started
     * @param now the current time
     */
    public SpendLedger(SpendLimits limits, List<SpendTotal> stored, Instant now) {
        this.limits = Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(now, "now");
        day = epochDay(now);
        month = monthStart(now);
        for (SpendTotal total : stored) {
            if (total.period() == Period.DAY && total.periodStartEpochDay() == day) {
                Account account = account(new Key(total.scope(), total.scopeId()));
                account.spentDay += total.nanoUsd();
                account.requestsDay += total.requests();
            } else if (total.period() == Period.MONTH && total.periodStartEpochDay() == month) {
                Account account = account(new Key(total.scope(), total.scopeId()));
                account.spentMonth += total.nanoUsd();
                account.requestsMonth += total.requests();
            }
        }
    }

    /** One scope's figures for the current periods, in nano-USD and requests. */
    public record Usage(long spentDayNanoUsd, long spentMonthNanoUsd, long reservedNanoUsd,
                        long requestsDay, long requestsMonth) {
    }

    /** A granted hold on budget, or the refusal that took its place. Settles at most once. */
    public static final class Reservation {
        private final List<Key> keys;
        private final long estimateNanoUsd;
        private final String refusal;
        private boolean closed;

        private Reservation(List<Key> keys, long estimateNanoUsd, String refusal) {
            this.keys = keys;
            this.estimateNanoUsd = estimateNanoUsd;
            this.refusal = refusal;
        }

        /** A refusal decided before the ledger was asked, such as {@link SpendPacing}'s; it holds nothing. */
        public static Reservation refused(String code) {
            return new Reservation(List.of(), 0, Objects.requireNonNull(code, "code"));
        }

        /** Whether budget is held for the request. */
        public boolean granted() {
            return refusal == null;
        }

        /** The cap that refused the request, or empty for a granted reservation. */
        public Optional<String> refusal() {
            return Optional.ofNullable(refusal);
        }

        /** The worst-case cost held, in nano-USD. */
        public long estimateNanoUsd() {
            return estimateNanoUsd;
        }
    }

    /** How many requests of this scope were admitted in the sixty seconds before now. */
    public synchronized int requestsLastMinute(Scope scope, UUID id, Instant now) {
        roll(now);
        Account account = accounts.get(new Key(scope, id));
        return account == null ? 0 : account.admitted(now.toEpochMilli()).size();
    }

    /** Reports the cap that would refuse a request of this estimate now, without holding anything. */
    public Optional<String> refusal(Optional<UUID> player, UUID actor, long estimateNanoUsd, Instant now) {
        return explain(player, actor, estimateNanoUsd, now).map(SpendRefusal::code);
    }

    /** As {@link #refusal}, with what the cap saw, what it allows and when it clears. */
    public synchronized Optional<SpendRefusal> explain(Optional<UUID> player, UUID actor, long estimateNanoUsd, Instant now) {
        roll(now);
        return Optional.ofNullable(refusalOf(keys(player, actor), estimateNanoUsd, now));
    }

    /** When a scope that has used up this many requests a minute, or more, is next below that number. */
    synchronized Instant belowRateAt(Scope scope, UUID id, int perMinute, Instant now) {
        roll(now);
        Account account = accounts.get(new Key(scope, id));
        return account == null ? now : account.belowRateAt(perMinute, now);
    }

    /**
     * Holds {@code estimateNanoUsd} against every scope the request belongs to, or refuses it.
     *
     * @param player the player the request is made for, when there is one
     * @param actor the Core actor the request concerns
     * @param estimateNanoUsd the most the request can cost, at least 0
     * @param now the current time
     * @return a reservation to settle exactly once, or a refusal that needs no settling
     */
    public synchronized Reservation reserve(Optional<UUID> player, UUID actor, long estimateNanoUsd, Instant now) {
        if (estimateNanoUsd < 0) {
            throw new IllegalArgumentException("A spend estimate must not be negative.");
        }
        roll(now);
        List<Key> keys = keys(player, actor);
        SpendRefusal refusal = refusalOf(keys, estimateNanoUsd, now);
        if (refusal != null) {
            return new Reservation(List.of(), estimateNanoUsd, refusal.code());
        }
        long nowMillis = now.toEpochMilli();
        for (Key key : keys) {
            Account account = account(key);
            account.reserved += estimateNanoUsd;
            account.admitted(nowMillis).addLast(nowMillis);
        }
        return new Reservation(keys, estimateNanoUsd, null);
    }

    /**
     * Replaces a reservation with what the request cost.
     *
     * @param reservation a reservation from {@link #reserve}; a refusal or an already settled one changes nothing
     * @param nanoUsd the cost to record, at least 0
     * @param ran whether a provider request ran and counts as one; false records nothing
     * @param now the current time
     * @return the increments to save, empty when nothing was recorded
     */
    public synchronized List<SpendTotal> settle(Reservation reservation, long nanoUsd, boolean ran, Instant now) {
        Objects.requireNonNull(reservation, "reservation");
        if (nanoUsd < 0 || (!ran && nanoUsd != 0)) {
            throw new IllegalArgumentException("A settled cost must not be negative, and only a request that ran has one.");
        }
        if (!reservation.granted() || reservation.closed) {
            return List.of();
        }
        reservation.closed = true;
        roll(now);
        List<SpendTotal> increments = new ArrayList<>();
        for (Key key : reservation.keys) {
            Account account = account(key);
            account.reserved = Math.max(0, account.reserved - reservation.estimateNanoUsd);
            if (ran) {
                account.spentDay += nanoUsd;
                account.spentMonth += nanoUsd;
                account.requestsDay++;
                account.requestsMonth++;
                increments.add(new SpendTotal(key.scope, key.id, Period.DAY, day, nanoUsd, 1));
                increments.add(new SpendTotal(key.scope, key.id, Period.MONTH, month, nanoUsd, 1));
            }
        }
        return increments;
    }

    /** One scope's current figures; a scope with no activity reads all zeros. */
    public synchronized Usage usage(Scope scope, UUID id, Instant now) {
        roll(now);
        Account account = accounts.get(new Key(scope, id));
        return account == null ? new Usage(0, 0, 0, 0, 0) : account.usage();
    }

    /** The scopes of one kind that spent most this month, largest first, at most {@code limit}. */
    public synchronized List<Map.Entry<UUID, Usage>> top(Scope scope, int limit, Instant now) {
        roll(now);
        return accounts.entrySet().stream().filter(entry -> entry.getKey().scope == scope)
                .map(entry -> Map.entry(entry.getKey().id, entry.getValue().usage()))
                .sorted(Comparator.<Map.Entry<UUID, Usage>>comparingLong(entry -> entry.getValue().spentMonthNanoUsd())
                        .reversed().thenComparing(Map.Entry::getKey))
                .limit(Math.max(0, limit)).toList();
    }

    private SpendRefusal refusalOf(List<Key> keys, long estimate, Instant now) {
        long nowMillis = now.toEpochMilli();
        for (Key key : keys) {
            SpendLimits.Limit limit = limits.limit(key.scope);
            Account account = accounts.get(key);
            long spentDay = account == null ? 0 : account.spentDay;
            long spentMonth = account == null ? 0 : account.spentMonth;
            long reserved = account == null ? 0 : account.reserved;
            int lastMinute = account == null ? 0 : account.admitted(nowMillis).size();
            if (lastMinute >= limit.requestsPerMinute()) {
                return SpendRefusal.rate(key.scope, lastMinute, limit.requestsPerMinute(),
                        account.belowRateAt(limit.requestsPerMinute(), now));
            }
            if (exceeds(spentDay, reserved, estimate, limit.dailyNanoUsd())) {
                return SpendRefusal.day(key.scope, spentDay, reserved, estimate, limit.dailyNanoUsd(), now);
            }
            if (exceeds(spentMonth, reserved, estimate, limit.monthlyNanoUsd())) {
                return SpendRefusal.month(key.scope, spentMonth, reserved, estimate, limit.monthlyNanoUsd(), now);
            }
        }
        return null;
    }

    private static boolean exceeds(long spent, long reserved, long estimate, long cap) {
        // Compared by subtraction so three large terms cannot overflow.
        return spent > cap || reserved > cap - spent || estimate > cap - spent - reserved;
    }

    private static List<Key> keys(Optional<UUID> player, UUID actor) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(actor, "actor");
        List<Key> keys = new ArrayList<>(3);
        player.ifPresent(id -> keys.add(new Key(Scope.PLAYER, id)));
        keys.add(new Key(Scope.ACTOR, actor));
        keys.add(new Key(Scope.SERVER, SpendTotal.SERVER_ID));
        return keys;
    }

    private Account account(Key key) {
        return accounts.computeIfAbsent(key, ignored -> new Account());
    }

    /** Zeroes the totals of periods that ended; a clock that steps backwards changes nothing. */
    private void roll(Instant now) {
        long today = epochDay(now);
        if (today <= day) {
            return;
        }
        long thisMonth = monthStart(now);
        boolean newMonth = thisMonth > month;
        day = today;
        month = Math.max(month, thisMonth);
        accounts.values().forEach(account -> {
            account.spentDay = 0;
            account.requestsDay = 0;
            if (newMonth) {
                account.spentMonth = 0;
                account.requestsMonth = 0;
            }
        });
        accounts.values().removeIf(account -> account.reserved == 0 && account.spentMonth == 0
                && account.lastMinute.isEmpty());
    }


    /** The UTC epoch day of an instant. */
    public static long epochDay(Instant now) {
        return LocalDate.ofInstant(now, ZoneOffset.UTC).toEpochDay();
    }

    /** The UTC epoch day of the first day of an instant's calendar month. */
    public static long monthStart(Instant now) {
        return LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1).toEpochDay();
    }

    private record Key(Scope scope, UUID id) {
    }

    /** One scope's mutable figures, guarded by the ledger's monitor. */
    private static final class Account {
        private long spentDay;
        private long spentMonth;
        private long reserved;
        private long requestsDay;
        private long requestsMonth;
        /** When each request of the last minute was admitted, oldest first, in epoch milliseconds. */
        private final java.util.ArrayDeque<Long> lastMinute = new java.util.ArrayDeque<>();

        /** The admissions of the sixty seconds before this moment, older ones dropped. */
        private java.util.ArrayDeque<Long> admitted(long nowMillis) {
            while (!lastMinute.isEmpty() && lastMinute.peekFirst() <= nowMillis - WINDOW_MILLIS) {
                lastMinute.pollFirst();
            }
            return lastMinute;
        }

        /** When enough of the last minute's admissions have aged out to leave fewer than this many. */
        private Instant belowRateAt(int perMinute, Instant now) {
            java.util.ArrayDeque<Long> counted = admitted(now.toEpochMilli());
            return counted.stream().skip(Math.max(0, counted.size() - perMinute)).findFirst()
                    .filter(ignored -> counted.size() >= perMinute)
                    .map(oldest -> Instant.ofEpochMilli(oldest + WINDOW_MILLIS)).orElse(now);
        }

        private Usage usage() {
            return new Usage(spentDay, spentMonth, reserved, requestsDay, requestsMonth);
        }
    }
}
