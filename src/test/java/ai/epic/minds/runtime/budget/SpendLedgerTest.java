package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.budget.SpendTotal.Period;
import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Exercises the spend caps as pure accounting with supplied instants: which cap refuses, what a
 * reservation holds, what settles into the saved increments, and how days, months and minutes
 * roll over. Amounts are nano-USD; one cent is 10,000,000. No clock, store or provider is used.
 */
final class SpendLedgerTest {
    private static final long CENT = 10_000_000L;
    private static final Instant NOON = Instant.parse("2026-11-09T12:00:00Z");
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    /** Server 100c a month and 20c a day; player 10c and 5c; actor 8c and 4c; rates 100, 3 and 100 a minute. */
    private final SpendLimits limits = new SpendLimits(new SpendLimits.Limit(100 * CENT, 20 * CENT, 100),
            new SpendLimits.Limit(10 * CENT, 5 * CENT, 3), new SpendLimits.Limit(8 * CENT, 4 * CENT, 100), false);

    @Test
    void aReservationHoldsItsEstimateSoConcurrentRequestsCannotTogetherPassACap() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        SpendLedger.Reservation first = ledger.reserve(Optional.of(player), actor, 2 * CENT, NOON);
        SpendLedger.Reservation second = ledger.reserve(Optional.of(player), actor, 2 * CENT, NOON);
        assertTrue(first.granted() && second.granted());

        // The actor's 4c day is fully held by the two estimates, before either has settled.
        SpendLedger.Reservation third = ledger.reserve(Optional.of(player), actor, 1, NOON);
        assertEquals(Optional.of("spend_actor_day"), third.refusal());
        assertEquals(4 * CENT, ledger.usage(Scope.ACTOR, actor, NOON).reservedNanoUsd());

        // Settling at the real, smaller cost frees the difference.
        ledger.settle(first, CENT / 2, true, NOON);
        ledger.settle(second, CENT / 2, true, NOON);
        assertTrue(ledger.reserve(Optional.of(player), actor, 2 * CENT, NOON).granted());
        assertEquals(CENT, ledger.usage(Scope.PLAYER, player, NOON).spentDayNanoUsd());
    }

    @Test
    void theMostSpecificFailingCapIsNamedPlayerBeforeActorBeforeServer() {
        SpendLedger ledger = new SpendLedger(limits, List.of(
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, SpendLedger.monthStart(NOON), 10 * CENT, 40),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, SpendLedger.epochDay(NOON), 20 * CENT, 90)),
                NOON);

        assertEquals(Optional.of("spend_player_month"), ledger.refusal(Optional.of(player), actor, CENT, NOON));
        assertEquals(Optional.of("spend_server_day"), ledger.refusal(Optional.of(UUID.randomUUID()), actor, CENT, NOON));
        assertEquals(Optional.of("spend_server_day"), ledger.refusal(Optional.empty(), UUID.randomUUID(), CENT, NOON));
    }

    @Test
    void storedTotalsOfOtherPeriodsAreIgnoredAndCurrentOnesCount() {
        long yesterday = SpendLedger.epochDay(NOON) - 1;
        SpendLedger ledger = new SpendLedger(limits, List.of(
                new SpendTotal(Scope.PLAYER, player, Period.DAY, yesterday, 5 * CENT, 9),
                new SpendTotal(Scope.PLAYER, player, Period.DAY, SpendLedger.epochDay(NOON), 3 * CENT, 6),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, SpendLedger.monthStart(NOON), 7 * CENT, 30)), NOON);

        SpendLedger.Usage usage = ledger.usage(Scope.PLAYER, player, NOON);
        assertEquals(3 * CENT, usage.spentDayNanoUsd());
        assertEquals(7 * CENT, usage.spentMonthNanoUsd());
        assertEquals(6, usage.requestsDay());
        assertEquals(Optional.of("spend_player_day"), ledger.refusal(Optional.of(player), actor, 3 * CENT, NOON));
        assertTrue(ledger.refusal(Optional.of(player), actor, 2 * CENT, NOON).isEmpty());
    }

    @Test
    void aRefusalNamesItsKeyWhatItSawAndWhenTimeAloneClearsIt() {
        SpendLedger ledger = new SpendLedger(limits, List.of(
                new SpendTotal(Scope.PLAYER, player, Period.DAY, SpendLedger.epochDay(NOON), 4 * CENT, 40),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, SpendLedger.monthStart(NOON), 4 * CENT, 40)), NOON);
        UUID other = UUID.randomUUID();
        for (int turn = 0; turn < 3; turn++) {
            ledger.reserve(Optional.of(other), UUID.randomUUID(), 1, NOON.plusSeconds(10L * turn));
        }

        assertEquals(new SpendRefusal("spend_player_day", "budget.player.daily-usd",
                        "$0.0400 spent today and $0.0000 held for running requests; the next request may cost up to $0.0200",
                        "$0.05 a day", Optional.of(Instant.parse("2026-11-10T00:00:00Z"))),
                ledger.explain(Optional.of(player), actor, 2 * CENT, NOON).orElseThrow());
        assertEquals(new SpendRefusal("spend_player_rate", "budget.player.requests-per-minute",
                        "3 requests in the last 60 seconds", "3 requests in any 60 seconds", Optional.of(NOON.plusSeconds(60))),
                ledger.explain(Optional.of(other), actor, 1, NOON.plusSeconds(30)).orElseThrow());
        assertTrue(ledger.explain(Optional.of(other), actor, 1, NOON.plusSeconds(60)).isEmpty());
        assertEquals(Optional.empty(), ledger.explain(Optional.of(player), actor, 6 * CENT, NOON).orElseThrow().clearsAt(),
                "a request that may cost more than the whole cap never passes by waiting");
        assertEquals(Optional.empty(), ledger.explain(Optional.of(player), actor, CENT, NOON));
    }

    @Test
    void aSettledRequestYieldsOneDayAndOneMonthIncrementForEveryScope() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        SpendLedger.Reservation reservation = ledger.reserve(Optional.of(player), actor, 2 * CENT, NOON);

        List<SpendTotal> saved = ledger.settle(reservation, CENT, true, NOON);

        long day = SpendLedger.epochDay(NOON);
        long month = SpendLedger.monthStart(NOON);
        assertEquals(List.of(
                new SpendTotal(Scope.PLAYER, player, Period.DAY, day, CENT, 1),
                new SpendTotal(Scope.PLAYER, player, Period.MONTH, month, CENT, 1),
                new SpendTotal(Scope.ACTOR, actor, Period.DAY, day, CENT, 1),
                new SpendTotal(Scope.ACTOR, actor, Period.MONTH, month, CENT, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, day, CENT, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH, month, CENT, 1)), saved);
        assertTrue(ledger.settle(reservation, CENT, true, NOON).isEmpty(), "A reservation settles once.");
        assertEquals(CENT, ledger.usage(Scope.SERVER, SpendTotal.SERVER_ID, NOON).spentMonthNanoUsd());
    }

    @Test
    void aRequestThatNeverRanGivesItsHoldBackAndRecordsNothing() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        SpendLedger.Reservation reservation = ledger.reserve(Optional.of(player), actor, 4 * CENT, NOON);

        assertTrue(ledger.settle(reservation, 0, false, NOON).isEmpty());

        SpendLedger.Usage usage = ledger.usage(Scope.ACTOR, actor, NOON);
        assertEquals(0, usage.reservedNanoUsd());
        assertEquals(0, usage.spentDayNanoUsd());
        assertEquals(0, usage.requestsDay());
        assertThrows(IllegalArgumentException.class,
                () -> ledger.settle(ledger.reserve(Optional.empty(), actor, CENT, NOON), CENT, false, NOON));
    }

    @Test
    void theRateLimitCountsTheLastSixtySecondsAcrossAMinutesTurn() {
        // As on the test server on 2026-11-15: a limit of three, four lines in six seconds across a minute's turn.
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        Instant first = NOON.plusSeconds(58);
        for (int turn = 0; turn < 3; turn++) {
            ledger.settle(ledger.reserve(Optional.of(player), UUID.randomUUID(), 1, first.plusSeconds(2L * turn)),
                    1, true, first.plusSeconds(2L * turn));
        }
        assertEquals(Optional.of("spend_player_rate"),
                ledger.reserve(Optional.of(player), actor, 1, NOON.plusSeconds(64)).refusal(),
                "the fourth inside sixty seconds is refused, whatever the clock minute");
        assertEquals(Optional.of("spend_player_rate"),
                ledger.reserve(Optional.of(player), actor, 1, NOON.plusSeconds(117)).refusal());
        assertTrue(ledger.reserve(Optional.of(player), actor, 1, NOON.plusSeconds(118)).granted(),
                "the first falls out of the window sixty seconds after it was admitted");
    }

    @Test
    void theRateLimitCountsAdmittedRequestsInTheLastMinute() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        for (int turn = 0; turn < 3; turn++) {
            ledger.settle(ledger.reserve(Optional.of(player), UUID.randomUUID(), 1, NOON), 0, false, NOON);
        }

        assertEquals(Optional.of("spend_player_rate"),
                ledger.reserve(Optional.of(player), actor, 1, NOON.plusSeconds(59)).refusal());
        assertTrue(ledger.reserve(Optional.of(player), actor, 1, NOON.plusSeconds(60)).granted(),
                "Sixty seconds on, the first three have left the window.");
        assertTrue(ledger.reserve(Optional.of(UUID.randomUUID()), actor, 1, NOON.plusSeconds(1)).granted(),
                "Another player has their own count.");
    }

    @Test
    void aNewDayClearsDailyTotalsAndANewMonthClearsMonthlyOnes() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        ledger.settle(ledger.reserve(Optional.of(player), actor, 4 * CENT, NOON), 4 * CENT, true, NOON);
        assertEquals(Optional.of("spend_actor_day"), ledger.refusal(Optional.of(player), actor, CENT, NOON));

        Instant tomorrow = NOON.plus(Duration.ofDays(1));
        assertTrue(ledger.refusal(Optional.of(player), actor, CENT, tomorrow).isEmpty());
        assertEquals(0, ledger.usage(Scope.ACTOR, actor, tomorrow).spentDayNanoUsd());
        assertEquals(4 * CENT, ledger.usage(Scope.ACTOR, actor, tomorrow).spentMonthNanoUsd());

        ledger.settle(ledger.reserve(Optional.of(player), actor, 4 * CENT, tomorrow), 4 * CENT, true, tomorrow);
        Instant dayThree = tomorrow.plus(Duration.ofDays(1));
        assertEquals(Optional.of("spend_actor_month"), ledger.refusal(Optional.of(player), actor, CENT, dayThree),
                "The 8c month is spent even though the day is new.");

        Instant december = Instant.parse("2026-12-01T00:00:01Z");
        assertTrue(ledger.refusal(Optional.of(player), actor, CENT, december).isEmpty());
        assertEquals(0, ledger.usage(Scope.ACTOR, actor, december).spentMonthNanoUsd());
    }

    @Test
    void aRequestSettledAfterMidnightIsChargedToTheNewDayAndAClockStepBackChangesNothing() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        SpendLedger.Reservation reservation = ledger.reserve(Optional.of(player), actor, 2 * CENT, NOON);
        Instant tomorrow = NOON.plus(Duration.ofDays(1));

        List<SpendTotal> saved = ledger.settle(reservation, CENT, true, tomorrow);

        assertEquals(SpendLedger.epochDay(tomorrow), saved.getFirst().periodStartEpochDay());
        assertEquals(CENT, ledger.usage(Scope.PLAYER, player, NOON).spentDayNanoUsd(),
                "An earlier instant does not roll the ledger back or reset a period.");
    }

    @Test
    void topListsTheLargestMonthlySpendersOfOneScope() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        UUID small = UUID.randomUUID();
        ledger.settle(ledger.reserve(Optional.of(player), actor, 3 * CENT, NOON), 3 * CENT, true, NOON);
        ledger.settle(ledger.reserve(Optional.of(small), UUID.randomUUID(), CENT, NOON), CENT, true, NOON);

        assertEquals(List.of(player, small),
                ledger.top(Scope.PLAYER, 5, NOON).stream().map(java.util.Map.Entry::getKey).toList());
        assertEquals(1, ledger.top(Scope.PLAYER, 1, NOON).size());
        assertFalse(ledger.top(Scope.ACTOR, 5, NOON).isEmpty());
    }

    @Test
    void rejectsNegativeAmounts() {
        SpendLedger ledger = new SpendLedger(limits, List.of(), NOON);
        assertThrows(IllegalArgumentException.class, () -> ledger.reserve(Optional.empty(), actor, -1, NOON));
        assertThrows(IllegalArgumentException.class, () -> new SpendTotal(Scope.PLAYER, player, Period.DAY, 0, -1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new SpendTotal(Scope.PLAYER, SpendTotal.SERVER_ID, Period.DAY, 0, 0, 0));
    }
}
