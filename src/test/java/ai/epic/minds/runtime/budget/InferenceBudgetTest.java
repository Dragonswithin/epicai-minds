package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.runtime.budget.SpendTotal.Period;
import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Verifies how a request is priced, charged, logged and saved, and that explaining a refusal or
 * reporting the spend agrees with both and leaves no trace, with a fixed clock, Claude Haiku
 * 5.5 prices, a captured logger and a hand-completed saver in place of storage. No provider,
 * database or Paper server participates.
 */
final class InferenceBudgetTest {
    private static final Instant NOON = Instant.parse("2026-11-09T12:00:00Z");
    private static final ModelPricing HAIKU = ModelPricing.known("claude-haiku-5-5").orElseThrow();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final List<List<SpendTotal>> saves = new ArrayList<>();
    private final List<CompletableFuture<Void>> saveResults = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();
    private final Logger logger = capturingLogger();
    private boolean completeSavesAtOnce = true;

    @Test
    void measuredUsageIsChargedExactlyToPlayerActorAndServerAndSaved() {
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        LanguageModelRequest request = request(4_000);

        InferenceBudget.Admission admission = budget.admit(Optional.of(player), actor, request);
        assertTrue(admission.granted());
        admission.settle(LanguageModelResult.completed(request, "Hello.")
                .withUsage(ModelUsage.measured(2_000, 100, 0, 0).withElapsedMillis(640)));

        long cost = 2_000 * 100 + 100 * 500;
        long day = SpendLedger.epochDay(NOON);
        assertEquals(6, saves.getFirst().size());
        assertTrue(saves.getFirst().contains(new SpendTotal(Scope.PLAYER, player, Period.DAY, day, cost, 1)));
        assertTrue(saves.getFirst().contains(new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH,
                SpendLedger.monthStart(NOON), cost, 1)));
        assertEquals(1, logged.size());
        assertTrue(logged.getFirst().contains("intent=DIALOGUE outcome=COMPLETED ms=640 input=2000 output=100"));
        assertTrue(logged.getFirst().contains("cost_usd=0.000250"));
        assertTrue(logged.getFirst().contains("player=" + player) && logged.getFirst().contains("actor=" + actor));
        assertFalse(logged.getFirst().contains("Hello."), "No reply text reaches the log.");
        admission.settle(null);
        assertEquals(1, saves.size(), "An admission settles once.");
    }

    @Test
    void aSentRequestWithNoResultOrUnknownUsageIsChargedItsWholeReservation() {
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        LanguageModelRequest request = request(4_000);
        // The fake wire contains 4,000 ASCII bytes; reserve those +512 at cache-write rate and the output ceiling.
        long reservation = (4_000 + 512) * 125L + 2_048 * 500L;

        budget.admit(Optional.of(player), actor, request).settle(null);
        budget.admit(Optional.of(player), actor, request)
                .settle(LanguageModelResult.unavailable(request, "model_deadline_exceeded").withUsage(ModelUsage.unknown()));

        assertEquals(2, saves.size());
        assertEquals(reservation, saves.get(0).getFirst().nanoUsd());
        assertEquals(reservation, saves.get(1).getFirst().nanoUsd());
        assertTrue(logged.get(0).contains("outcome=NO_RESULT") && logged.get(0).contains("usage=unknown"));
        assertTrue(logged.get(1).contains("outcome=UNAVAILABLE(model_deadline_exceeded)"));
    }

    @Test
    void aRequestThatWasNeverSentIsFreeUnloggedAndUnsaved() {
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        LanguageModelRequest request = request(4_000);

        budget.admit(Optional.of(player), actor, request).release();
        budget.admit(Optional.of(player), actor, request)
                .settle(LanguageModelResult.unavailable(request, "model_queue_full"));

        assertTrue(saves.isEmpty());
        assertTrue(logged.isEmpty());
        assertTrue(budget.describe(Optional.of(player)).get(1).contains("$0.0000 of $3.00 today (0 requests)"));
    }

    @Test
    void aCappedPlayerIsRefusedBeforeAnythingIsSentAndTheRefusalIsLoggedOnce() {
        SpendLimits tight = new SpendLimits(new SpendLimits.Limit(1_000_000_000L, 1_000_000_000L, 60),
                new SpendLimits.Limit(2_000_000, 2_000_000, 60), new SpendLimits.Limit(1_000_000_000L, 1_000_000_000L, 60),
                true);
        InferenceBudget budget = budget(tight);
        LanguageModelRequest request = request(1_000);
        // The fake 1,000-byte wire +512 and 2,048 output tokens reserve1,213,000 nano-USD; two exceed the cap.
        InferenceBudget.Admission first = budget.admit(Optional.of(player), actor, request);
        InferenceBudget.Admission second = budget.admit(Optional.of(player), actor, request);
        InferenceBudget.Admission third = budget.admit(Optional.of(player), actor, request);

        assertTrue(first.granted());
        assertEquals(Optional.of("spend_player_day"), second.refusal());
        assertEquals(Optional.of("spend_player_day"), third.refusal());
        assertEquals(Optional.of("spend_player_day"), budget.refusal(Optional.of(player), actor));
        assertTrue(budget.refusal(Optional.of(UUID.randomUUID()), actor).isEmpty());
        assertEquals(1, logged.stream().filter(line -> line.contains("spend_player_day")).count());
        second.settle(null);
        assertTrue(saves.isEmpty(), "A refused admission charges nothing.");
    }

    @Test
    void aFailedSaveKeepsItsAmountsAndTheNextSettlementSavesBoth() {
        completeSavesAtOnce = false;
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        LanguageModelRequest request = request(4_000);
        ModelUsage usage = ModelUsage.measured(1_000, 0, 0, 0);

        budget.admit(Optional.of(player), actor, request).settle(LanguageModelResult.completed(request, "a").withUsage(usage));
        budget.admit(Optional.of(player), actor, request).settle(LanguageModelResult.completed(request, "b").withUsage(usage));
        assertEquals(1, saves.size(), "One save runs at a time; the second settlement waits.");
        saveResults.getFirst().completeExceptionally(new IllegalStateException("database down"));
        assertEquals(1, logged.stream().filter(line -> line.contains("could not be saved")).count());

        CompletableFuture<Void> flushed = budget.flush();
        assertEquals(2, saves.size());
        assertEquals(2 * 1_000 * 100L, saves.get(1).getFirst().nanoUsd(), "The lost amount is saved with the new one.");
        assertEquals(2, saves.get(1).getFirst().requests());
        assertFalse(flushed.isDone());
        saveResults.get(1).complete(null);
        assertTrue(flushed.isDone());
        assertTrue(budget.flush().isDone(), "Nothing is pending after a successful save.");
    }

    @Test
    void aPlayersTurnIsReservedAndChargedAtItsOwnModelsPricesAndACueAtTheOrdinaryOnes() {
        ModelPricing sonnet = ModelPricing.known("claude-sonnet-5-5").orElseThrow();
        InferenceBudget.Rate spokenRate = new InferenceBudget.Rate(sonnet, intent -> 4_096);
        InferenceBudget.Rate ordinaryRate = new InferenceBudget.Rate(HAIKU, intent -> 2_048);
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()))
                .pricedBy(request -> ai.epic.minds.llm.PlayerTurnModel.applies(request) ? spokenRate : ordinaryRate, spokenRate);
        long day = SpendLedger.epochDay(NOON);
        ModelUsage usage = ModelUsage.measured(2_000, 100, 0, 0);

        LanguageModelRequest spoken = request(4_000);
        budget.admit(Optional.of(player), actor, spoken).settle(LanguageModelResult.completed(spoken, "Hello.").withUsage(usage));
        assertTrue(saves.get(0).contains(new SpendTotal(Scope.PLAYER, player, Period.DAY, day, 2_000 * 2_000L + 100 * 10_000L, 1)));

        LanguageModelRequest cue = new LanguageModelRequest(actor, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "x".repeat(3_995), "[A visitor is nearby and looking your way.]", 256);
        budget.admit(Optional.of(player), actor, cue).settle(LanguageModelResult.completed(cue, "Morning.").withUsage(usage));
        assertTrue(saves.get(1).contains(new SpendTotal(Scope.PLAYER, player, Period.DAY, day, 2_000 * 100L + 100 * 500L, 1)));

        // An unknown outcome is charged its reservation, which was made at the dearer model's worst case.
        LanguageModelRequest lost = request(4_000);
        budget.admit(Optional.of(player), actor, lost)
                .settle(LanguageModelResult.unavailable(lost, "model_deadline_exceeded").withUsage(ModelUsage.unknown()));
        long charged = saves.get(2).stream().filter(total -> total.scope() == Scope.PLAYER && total.period() == Period.DAY)
                .findFirst().orElseThrow().nanoUsd();
        assertTrue(charged >= sonnet.worstCaseNanoUsd(4_000, 4_096), "reserved at Sonnet's worst case and its own ceiling: " + charged);
    }

    @Test
    void storedTotalsCountAgainstTheCapsAfterARestart() {
        SpendLimits limits = SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration());
        List<SpendTotal> stored = List.of(new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH,
                SpendLedger.monthStart(NOON), limits.server().monthlyNanoUsd(), 9_000));
        InferenceBudget budget = new InferenceBudget(limits, stored, HAIKU, intent -> 2_048, request -> request.instruction() + request.context() + request.input(), fixedClock(),
                this::save, logger);

        assertEquals(Optional.of("spend_server_month"), budget.admit(Optional.of(player), actor, request(100)).refusal());
        assertTrue(budget.describe(Optional.empty()).getFirst().contains("$200.0000 of $200.00 this month (9000 requests)"));
    }

    @Test
    void theUnmeteredBudgetAdmitsEverythingAndRecordsNoCost() {
        InferenceBudget budget = InferenceBudget.unmetered();
        LanguageModelRequest request = request(30_000);
        InferenceBudget.Admission admission = budget.admit(Optional.of(player), actor, request);
        assertTrue(admission.granted());
        admission.settle(null);
        assertTrue(budget.refusal(Optional.of(player), actor).isEmpty());
        assertTrue(budget.flush().isDone());
    }

    @Test
    void pacingStepsDownUnaskedTalkThenRateThenTiresAPlayerAndLogsEachChange() {
        long usd = 1_000_000_000L;
        SpendPacing.Settings on = new SpendPacing.Settings(true, 200 * usd, 0, 10, 3, 15,
                new double[]{1.2, 1.4, 1.6, 1.8});
        // Noon on the 9th of a 30-day month: (200 - 20) / 22 = 8.18 USD allowed today; 5 spent is pace 1.22, step 1.
        List<SpendTotal> stored = List.of(
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, SpendLedger.epochDay(NOON), 5 * usd, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH, SpendLedger.monthStart(NOON),
                        5 * usd, 1));
        InferenceBudget budget = new InferenceBudget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()),
                on, stored, HAIKU, intent -> 2_048, request -> request.instruction() + request.context() + request.input(), fixedClock(), this::save, logger);
        assertEquals(1, budget.step(Optional.empty()));
        assertTrue(logged.getLast().startsWith("Spend pacing: step=1 pace=1.22 allowance_usd=8.181818"), logged.getLast());
        LanguageModelRequest talk = new LanguageModelRequest(actor, UUID.randomUUID(),
                LanguageModelRequest.Intent.RESIDENT_EXCHANGE, "", "x", "Hello", 256);
        assertEquals(Optional.of("spend_pace_unasked"), budget.admit(Optional.empty(), actor, talk).refusal());
        assertEquals(Optional.of("spend_pace_unasked"), budget.admit(Optional.of(player), actor, request(400).asPrewarm())
                .refusal(), "a cache pre-warm is unasked talk, though it is made for a player");
        assertTrue(budget.admit(Optional.of(player), actor, request(400)).granted(), "a player's line still goes");
        assertTrue(budget.describe(Optional.empty()).stream().anyMatch(line -> line.startsWith("Pacing: $")
                && line.contains("step 1 of 5") && line.contains("projected month end")));

        InferenceBudget spent = new InferenceBudget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()),
                on, List.of(
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, SpendLedger.epochDay(NOON), 9 * usd, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH, SpendLedger.monthStart(NOON), 9 * usd, 1)),
                HAIKU, intent -> 2_048, request -> request.instruction() + request.context() + request.input(), fixedClock(), this::save, logger);
        assertEquals(Optional.of("spend_pace_tired"), spent.refusal(Optional.of(player), actor),
                "the day's allowance spent, the resident is tired of talking");
    }

    @Test
    void aCachePrewarmReservesOneOutputTokenAndIsLoggedAsAPrewarm() {
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        LanguageModelRequest warm = request(4_000).asPrewarm();
        // The fake 4,000-byte wire +512 at cache-write rate and the one token the codec asks for.
        long reservation = (4_000 + 512) * 125L + 500L;

        budget.admit(Optional.of(player), actor, warm).settle(null);
        InferenceBudget.Admission measured = budget.admit(Optional.of(player), actor, warm);
        measured.settle(LanguageModelResult.unavailable(warm, "model_cache_prewarmed")
                .withUsage(ModelUsage.measured(24, 1, 3_752, 0)));

        assertEquals(reservation, saves.get(0).getFirst().nanoUsd());
        assertEquals(24 * 100 + 500 + 3_752 * 125, saves.get(1).getFirst().nanoUsd(), "billed at the cache-write price");
        assertTrue(logged.get(1).startsWith("Model request: intent=DIALOGUE_PREWARM outcome=UNAVAILABLE(model_cache_prewarmed)"),
                logged.get(1));
        assertTrue(logged.get(1).contains("cache_write=3752"));
    }

    @Test
    void anExplanationIsTheRefusalTheNextRequestWouldGetAndTheReportIsWhatUsagePrints() {
        SpendLimits tight = new SpendLimits(new SpendLimits.Limit(1_000_000_000L, 1_000_000_000L, 60),
                new SpendLimits.Limit(20_000_000, 20_000_000, 2), new SpendLimits.Limit(1_000_000_000L, 1_000_000_000L, 60),
                true);
        InferenceBudget budget = budget(tight);
        assertTrue(budget.explain(Optional.of(player), actor).isEmpty());

        budget.admit(Optional.of(player), actor, request(1_000));
        budget.admit(Optional.of(player), actor, request(1_000));
        logged.clear();
        SpendRefusal rate = budget.explain(Optional.of(player), actor).orElseThrow();
        SpendReport report = budget.report(Optional.of(player));

        assertTrue(logged.isEmpty(), "Neither read leaves a trace.");
        assertEquals("spend_player_rate", rate.code());
        assertEquals("budget.player.requests-per-minute", rate.rule());
        assertEquals(Optional.of(NOON.plusSeconds(60)), rate.clearsAt());
        assertEquals(budget.refusal(Optional.of(player), actor), Optional.of(rate.code()));
        assertTrue(budget.explain(Optional.of(UUID.randomUUID()), actor).isEmpty());
        assertEquals(budget.describe(Optional.of(player)), report.lines());
        assertEquals(2, report.player().orElseThrow().requestsLastMinute());
        assertEquals(2 * ((1_000 + 512) * 125L + 2_048 * 500L), report.player().orElseThrow().usage().reservedNanoUsd());
        assertTrue(report.pacing().isEmpty());
        assertTrue(saves.isEmpty());
    }

    @Test
    void aPacingRefusalIsExplainedWithoutLoggingTheStepThatTheNextRequestLogs() {
        long usd = 1_000_000_000L;
        SpendPacing.Settings on = new SpendPacing.Settings(true, 200 * usd, 0, 10, 3, 15, new double[]{1.2, 1.4, 1.6, 1.8});
        InferenceBudget spent = new InferenceBudget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()),
                on, List.of(
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.DAY, SpendLedger.epochDay(NOON), 9 * usd, 1),
                new SpendTotal(Scope.SERVER, SpendTotal.SERVER_ID, Period.MONTH, SpendLedger.monthStart(NOON), 9 * usd, 1)),
                HAIKU, intent -> 2_048, request -> request.input(), fixedClock(), this::save, logger);

        SpendRefusal tired = spent.explain(Optional.of(player), actor).orElseThrow();
        SpendReport.Pace pace = spent.report(Optional.empty()).pacing().orElseThrow();
        assertTrue(logged.isEmpty(), "Asking neither notes nor logs a change of the step.");
        assertEquals("spend_pace_tired", tired.code());
        assertEquals(Optional.of(Instant.parse("2026-11-10T00:00:00Z")), tired.clearsAt());
        assertTrue(tired.seen().startsWith("step 5 of 5, with $9.0000 of today's $8.18 allowance spent"), tired.seen());
        assertEquals(SpendPacing.REFUSE, pace.step());
        assertEquals(191 * usd, pace.leftNanoUsd());

        assertEquals(Optional.of(tired.code()), spent.refusal(Optional.of(player), actor));
        assertTrue(logged.getFirst().startsWith("Spend pacing: step=5"), "The next request still logs the change.");
        assertEquals(spent.describe(Optional.empty()), spent.report(Optional.empty()).lines());
    }

    @Test
    void withPacingOffNothingChangesAndTheUsageSaysSo() {
        InferenceBudget budget = budget(SpendLimits.from(new org.bukkit.configuration.MemoryConfiguration()));
        assertEquals(0, budget.step(Optional.of(player)));
        assertTrue(budget.describe(Optional.empty()).contains("Pacing: off (budget.pacing.enabled); only the hard caps apply"));
    }

    private InferenceBudget budget(SpendLimits limits) {
        return new InferenceBudget(limits, List.of(), HAIKU, intent -> 2_048, request -> request.instruction() + request.context() + request.input(), fixedClock(), this::save, logger);
    }

    private CompletableFuture<Void> save(List<SpendTotal> increments) {
        saves.add(increments);
        CompletableFuture<Void> result = completeSavesAtOnce ? CompletableFuture.completedFuture(null)
                : new CompletableFuture<>();
        saveResults.add(result);
        return result;
    }

    private static Clock fixedClock() {
        return Clock.fixed(NOON, ZoneOffset.UTC);
    }

    private LanguageModelRequest request(int promptCharacters) {
        return new LanguageModelRequest(actor, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "x".repeat(promptCharacters - 5), "Hello", 256);
    }

    private Logger capturingLogger() {
        Logger capture = Logger.getAnonymousLogger();
        capture.setUseParentHandlers(false);
        capture.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return capture;
    }
}
