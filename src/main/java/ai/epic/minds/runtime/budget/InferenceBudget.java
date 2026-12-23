package ai.epic.minds.runtime.budget;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.runtime.budget.SpendTotal.Scope;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.logging.Logger;

/**
 * Decides whether a model request may be sent, and records what each sent request cost.
 *
 * <p>{@code ActorMindService}, and its {@code DetachedMind} for a request outside any conversation,
 * calls {@link #admit} on the server thread before it hands a request to the provider. The
 * admission holds the request's conservative worst-case allowance in the {@link SpendLedger}:
 * one token per UTF-8 byte of the selected provider's complete encoded request, plus framing
 * margin, all at the highest configured input/cache rate, plus the provider's output ceiling for the
 * intent, or one token for a cache pre-warm ({@link LanguageModelRequest#prewarm}), which asks for
 * no more. The caller then calls {@link Admission#settle} once with the provider's
 * result. Measured usage is priced exactly with {@link ModelPricing}. A request that was sent with
 * no readable usage, or was cancelled or failed without a result, is charged its whole
 * reservation, because a provider can bill work whose reply never arrived. A request that was
 * never sent is charged nothing.
 *
 * <p>With {@code budget.pacing.enabled} the admission first asks {@link SpendPacing} how far the
 * day has run ahead of its allowance ({@link #step}, worked out from the ledger and the players with
 * a dialogue turn in the last {@code active-minutes}; a pre-warm makes nobody active) and refuses by its step:
 * {@code spend_pace_unasked} for a request no player's line asked for (a cache pre-warm among them),
 * {@code spend_pace_rate} for a
 * player past half their per-minute cap, {@code spend_pace_tired} once the day's allowance, or the
 * player's share of it twice over, is spent. Those refusals hold nothing in the ledger. The callers
 * apply the steps between (a thinned memory, a smaller prompt) by asking {@link #step}. The hard
 * caps stay underneath as the backstop, and {@link #describe} adds a {@code Pacing:} line.
 *
 * <p>{@link #report} and {@link #explain} answer what was spent and why a player's line would be
 * refused without changing, reserving or logging anything; {@link #describe} and {@link #refusal}
 * are the same answers for callers whose question also logs a change of the pacing step.
 *
 * <p>Caps are enforced from memory. Settled increments are merged and handed to the supplied saver
 * one batch at a time; a failed save keeps its amounts, logs once and is retried with the next
 * settlement, so storage can delay but never loosen a cap. {@link #flush} saves what is pending
 * before the storage owner closes. An amount settled after the last successful save is lost if the
 * process dies, which undercounts by at most the requests in flight.
 *
 * <p>With {@code budget.log-usage} each request that ran logs one line of intent ({@code DIALOGUE_PREWARM}
 * for a pre-warm), outcome, time,
 * tokens and cost. A refusal logs once per cap and scope per day. No line carries prompt or reply
 * text. Methods are safe from any thread; the saver and the logger run outside this owner's lock.
 */
public final class InferenceBudget {
    /** Tokens added to every reservation for the wire format around the prompt. */
    private static final int RESERVED_OVERHEAD_TOKENS = 512;
    /** Advisory wire bytes assumed by {@link #refusal}; actual admission always encodes the full request. */
    private static final int TYPICAL_PROMPT_BYTES = 4_096;
    /** How many of the month's largest spenders a report names, players and actors each. */
    private static final int TOP_SPENDERS = 5;

    private final SpendLimits limits;
    private final SpendPacing.Settings pacing;
    /** Each player's last admitted dialogue turn, for who counts as active in {@link SpendPacing}. */
    private final Map<UUID, Instant> lastTurn = new java.util.concurrent.ConcurrentHashMap<>();
    private int loggedStep;
    private final SpendLedger ledger;
    private final ModelPricing pricing;
    /** What a request is reserved and charged at; the one model's rate unless {@link #pricedBy} names another rule. */
    private volatile Function<LanguageModelRequest, Rate> rateFor;
    /** The rate of a typical player turn, used where no request exists yet to ask about. */
    private volatile Rate playerTurnRate;

    /**
     * What one model charges and how much it may write: its token prices and its output ceiling for
     * each intent. A request is reserved at the worst case of both.
     */
    public record Rate(ModelPricing prices, ToIntFunction<LanguageModelRequest.Intent> maxOutputTokens) {
        public Rate {
            Objects.requireNonNull(prices, "prices");
            Objects.requireNonNull(maxOutputTokens, "maxOutputTokens");
        }
    }
    private final ToIntFunction<LanguageModelRequest.Intent> maxOutputTokens;
    private final Function<LanguageModelRequest, String> wireRequest;
    private final Clock clock;
    private final Function<List<SpendTotal>, CompletableFuture<Void>> saver;
    private final Logger logger;
    private final Map<SpendKey, long[]> unsaved = new LinkedHashMap<>();
    private final Set<String> refusalsLogged = new HashSet<>();
    private long refusalsLoggedDay;
    private final List<CompletableFuture<Void>> flushWaiters = new ArrayList<>();
    private boolean saving;
    private boolean saveFailureLogged;

    /**
     * Starts from stored totals; construction contacts nothing.
     *
     * @param limits the caps to enforce
     * @param stored totals saved before this process started
     * @param pricing what the selected model charges per token
     * @param maxOutputTokens the provider's output ceiling for each intent
     * @param wireRequest the selected provider's actual pure encoder, including history, setting,
     *     format, schema and escaping; it must perform no HTTP or service reads
     * @param clock wall clock for periods and rate windows
     * @param saver saves one batch of increments off the caller's thread; must return promptly
     * @param logger receives usage, refusal and save-failure lines
     */
    public InferenceBudget(SpendLimits limits, List<SpendTotal> stored, ModelPricing pricing,
                           ToIntFunction<LanguageModelRequest.Intent> maxOutputTokens,
                           Function<LanguageModelRequest, String> wireRequest, Clock clock,
                           Function<List<SpendTotal>, CompletableFuture<Void>> saver, Logger logger) {
        this(limits, SpendPacing.Settings.OFF, stored, pricing, maxOutputTokens, wireRequest, clock, saver, logger);
    }

    /**
     * As the eight-argument form, with spend paced to the month by {@code pacing}
     * ({@link SpendPacing}) ahead of the hard caps.
     */
    public InferenceBudget(SpendLimits limits, SpendPacing.Settings pacing, List<SpendTotal> stored, ModelPricing pricing,
                           ToIntFunction<LanguageModelRequest.Intent> maxOutputTokens,
                           Function<LanguageModelRequest, String> wireRequest, Clock clock,
                           Function<List<SpendTotal>, CompletableFuture<Void>> saver, Logger logger) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.pacing = Objects.requireNonNull(pacing, "pacing");
        this.pricing = Objects.requireNonNull(pricing, "pricing");
        Rate only = new Rate(pricing, maxOutputTokens);
        this.rateFor = request -> only;
        this.playerTurnRate = only;
        this.maxOutputTokens = Objects.requireNonNull(maxOutputTokens, "maxOutputTokens");
        this.wireRequest = Objects.requireNonNull(wireRequest, "wireRequest");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.saver = Objects.requireNonNull(saver, "saver");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.ledger = new SpendLedger(limits, List.copyOf(stored), clock.instant());
    }

    /**
     * Prices some requests at another model's rate, for a provider that sends them to that model.
     * Called once while the plugin is composed, before any request is admitted. A request is
     * reserved at the worst case of the prices and output ceiling this rule gives it and charged at
     * the same prices when its usage is measured, so a dearer model, or one allowed to write more,
     * can never be reserved or charged as the cheaper one.
     *
     * @param rule the rate of the model a request will be sent to; never null for any request
     * @param playerTurn the rate of a player's own spoken turn, used for the check made before a
     *     conversation opens, when there is no request yet
     * @return this budget
     */
    public InferenceBudget pricedBy(Function<LanguageModelRequest, Rate> rule, Rate playerTurn) {
        this.rateFor = Objects.requireNonNull(rule, "rule");
        this.playerTurnRate = Objects.requireNonNull(playerTurn, "playerTurn");
        return this;
    }

    /** A budget that prices everything at zero under caps nothing reaches, for callers that meter nothing. */
    public static InferenceBudget unmetered() {
        return new InferenceBudget(SpendLimits.unlimited(), List.of(), ModelPricing.FREE, intent -> 1, request -> "",
                Clock.systemUTC(), increments -> CompletableFuture.completedFuture(null),
                Logger.getLogger(InferenceBudget.class.getName()));
    }

    /**
     * Reports the cap that would refuse a typical request now, so a caller can decline early and say why.
     *
     * @param player the player the request would be made for, when there is one
     * @param actor the Core actor it would concern
     * @return the refusal code, or empty when a request would currently be admitted
     */
    public Optional<String> refusal(Optional<UUID> player, UUID actor) {
        step(player); // Logs a change of the server's step, as every request does.
        return explain(player, actor).map(SpendRefusal::code);
    }

    /**
     * As {@link #refusal}, with the rule that refuses, what it saw and when it clears. It changes and
     * logs nothing, so it may be asked at any time.
     */
    public Optional<SpendRefusal> explain(Optional<UUID> player, UUID actor) {
        Instant now = clock.instant();
        return paced(player, LanguageModelRequest.Intent.DIALOGUE, false, now).or(() -> ledger.explain(player, actor,
                estimate(playerTurnRate, LanguageModelRequest.Intent.DIALOGUE, false, TYPICAL_PROMPT_BYTES), now));
    }

    /**
     * Checks the complete encoded request against current hard limits without reserving money,
     * recording a request/rate event, changing active-player pacing or contacting a provider.
     * The existing dialogue fitter uses this for whole optional sources. This is not admission:
     * pacing and every hard limit are checked again when the final request reserves once.
     */
    public boolean fits(Optional<UUID> player, UUID actor, LanguageModelRequest request) {
        Objects.requireNonNull(request, "request");
        try {
            return ledger.refusal(player, actor, estimate(request), clock.instant()).isEmpty();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /**
     * Holds budget for one request, or refuses it.
     *
     * @param player the player the request is made for, when there is one
     * @param actor the Core actor it concerns
     * @param request the complete request that would be sent
     * @return an admission to settle or release exactly once when granted
     */
    public Admission admit(Optional<UUID> player, UUID actor, LanguageModelRequest request) {
        Objects.requireNonNull(request, "request");
        step(player); // Logs a change of the server's step.
        Optional<String> paced = paced(player, request.intent(), request.prewarm(), clock.instant()).map(SpendRefusal::code);
        if (paced.isPresent()) {
            logRefusal(paced.orElseThrow(), player, actor);
            return new Admission(player, actor, request, pricing, SpendLedger.Reservation.refused(paced.orElseThrow()));
        }
        if (player.isPresent() && request.intent() == LanguageModelRequest.Intent.DIALOGUE && !request.prewarm()) {
            lastTurn.put(player.orElseThrow(), clock.instant());
        }
        long maximum;
        try {
            maximum = estimate(request);
        } catch (RuntimeException | LinkageError unavailable) {
            // Failed encoding/measurement is not a zero estimate or permission to dispatch.
            String code = "spend_estimate_unavailable";
            logRefusal(code, player, actor);
            return new Admission(player, actor, request, pricing, SpendLedger.Reservation.refused(code));
        }
        SpendLedger.Reservation reservation = ledger.reserve(player, actor, maximum,
                clock.instant());
        reservation.refusal().ifPresent(code -> logRefusal(code, player, actor));
        // The same rule as the estimate above, read once more: it is a pure function of the request.
        return new Admission(player, actor, request, rateFor.apply(request).prices(), reservation);
    }

    /**
     * How far spend is stepped down now for this player, or for the server when none is named:
     * 0 when pacing is off or the day is on pace, up to {@link SpendPacing#REFUSE}. A change of the
     * server's step is logged once: {@code Spend pacing: step=<n> pace=<x> allowance_usd=<usd>
     * spent_today_usd=<usd> active=<n>}.
     */
    public int step(Optional<UUID> player) {
        if (!pacing.enabled()) {
            return 0;
        }
        Instant now = clock.instant();
        lastTurn.values().removeIf(at -> at.isBefore(activeSince(now)));
        SpendReport.Pace server = pace(now);
        boolean changed;
        synchronized (this) {
            changed = server.step() != loggedStep;
            loggedStep = server.step();
        }
        if (changed) {
            logger.info("Spend pacing: step=" + server.step() + " pace=" + String.format(Locale.ROOT, "%.2f", server.pace())
                    + " allowance_usd=" + usd(server.allowanceNanoUsd()) + " spent_today_usd=" + usd(server.spentTodayNanoUsd())
                    + " active=" + server.activePlayers());
        }
        return stepOf(player, server, now);
    }

    /** Where the server's pacing stands now, read without pruning or logging. */
    private SpendReport.Pace pace(Instant now) {
        SpendLedger.Usage server = ledger.usage(Scope.SERVER, SpendTotal.SERVER_ID, now);
        java.time.LocalDate today = java.time.LocalDate.ofInstant(now, java.time.ZoneOffset.UTC);
        long spentToday = server.spentDayNanoUsd();
        long allowance = SpendPacing.allowance(pacing, server.spentMonthNanoUsd() - spentToday, today);
        double pace = SpendPacing.pace(spentToday, allowance, now);
        long perDay = pace > 0 ? Math.round(allowance * pace) : allowance;
        int daysLeft = today.lengthOfMonth() - today.getDayOfMonth();
        int active = (int) lastTurn.values().stream().filter(at -> !at.isBefore(activeSince(now))).count();
        return new SpendReport.Pace(pacing.monthlyNanoUsd() - pacing.evaluationNanoUsd(), server.spentMonthNanoUsd(),
                spentToday, allowance, pace, SpendPacing.serverStep(pacing, spentToday, allowance, pace), active,
                server.spentMonthNanoUsd() + Math.max(0, perDay - spentToday) + perDay * daysLeft);
    }

    private Instant activeSince(Instant now) {
        return now.minusSeconds(pacing.activeMinutes() * 60L);
    }

    /** The named player's step, or the server's when none is named. */
    private int stepOf(Optional<UUID> player, SpendReport.Pace server, Instant now) {
        return player.map(id -> SpendPacing.playerStep(server.step(), ledger.usage(Scope.PLAYER, id, now).spentDayNanoUsd(),
                server.allowanceNanoUsd(), Math.max(1, server.activePlayers()))).orElse(server.step());
    }

    /**
     * The pacing refusal for a request of this intent now, or empty: a request no player's line
     * asked for, a cache pre-warm included, from step 1, a player's request from step 5 as the resident tired of talking, and a
     * player's request past half their per-minute cap from step 4. Logs nothing.
     */
    private Optional<SpendRefusal> paced(Optional<UUID> player, LanguageModelRequest.Intent intent, boolean prewarm,
                                         Instant now) {
        if (!pacing.enabled()) {
            return Optional.empty();
        }
        SpendReport.Pace server = pace(now);
        int step = stepOf(player, server, now);
        boolean unasked = prewarm || intent == LanguageModelRequest.Intent.RESIDENT_EXCHANGE
                || intent == LanguageModelRequest.Intent.PERSONA || intent == LanguageModelRequest.Intent.VILLAGE_NAME;
        if (unasked && step >= SpendPacing.UNASKED) {
            return Optional.of(SpendRefusal.unasked(server, step, now));
        }
        if (player.isEmpty() || step < SpendPacing.RATE) {
            return Optional.empty();
        }
        UUID id = player.orElseThrow();
        if (step >= SpendPacing.REFUSE) {
            return Optional.of(SpendRefusal.tired(server, step, ledger.usage(Scope.PLAYER, id, now).spentDayNanoUsd(), now));
        }
        int half = Math.max(1, limits.player().requestsPerMinute() / 2);
        int lastMinute = ledger.requestsLastMinute(Scope.PLAYER, id, now);
        return lastMinute < half ? Optional.empty() : Optional.of(SpendRefusal.slowed(server, step, lastMinute, half,
                ledger.belowRateAt(Scope.PLAYER, id, half, now)));
    }

    private long estimate(Rate rate, LanguageModelRequest.Intent intent, boolean prewarm, long wireBytes) {
        long inputTokens = Math.addExact(wireBytes, RESERVED_OVERHEAD_TOKENS);
        // A pre-warm's wire ceiling is one token (ClaudeMessagesCodec), so that is its worst case.
        int output = prewarm ? 1 : Math.max(1, rate.maxOutputTokens().applyAsInt(intent));
        return rate.prices().worstCaseNanoUsd(inputTokens, output);
    }

    private long estimate(LanguageModelRequest request) {
        String encoded = Objects.requireNonNull(wireRequest.apply(request), "encoded request");
        return estimate(Objects.requireNonNull(rateFor.apply(request), "request rate"), request.intent(),
                request.prewarm(), encoded.getBytes(StandardCharsets.UTF_8).length);
    }

    /** One request's hold on budget; {@link #settle} and {@link #release} act at most once between them. */
    public final class Admission {
        private final Optional<UUID> player;
        private final UUID actor;
        private final LanguageModelRequest.Intent intent;
        /** The intent as the usage line names it: {@code DIALOGUE_PREWARM} for a cache pre-warm. */
        private final String kind;
        private final SpendLedger.Reservation reservation;
        /** The prices this request was reserved at, and is charged at when its usage is measured. */
        private final ModelPricing charged;
        private final java.util.concurrent.atomic.AtomicBoolean outputReported = new java.util.concurrent.atomic.AtomicBoolean();

        private Admission(Optional<UUID> player, UUID actor, LanguageModelRequest request, ModelPricing charged,
                          SpendLedger.Reservation reservation) {
            this.charged = charged;
            this.player = player;
            this.actor = actor;
            this.intent = request.intent();
            this.kind = request.prewarm() ? intent + "_PREWARM" : intent.name();
            this.reservation = reservation;
        }

        /** Whether the request may be sent. */
        public boolean granted() {
            return reservation.granted();
        }

        /** The cap that refused the request, as {@code spend_<scope>_<rate|day|month>}; empty when granted. */
        public Optional<String> refusal() {
            return reservation.refusal();
        }

        /** Gives the hold back for a request that was never handed to the provider. */
        public void release() {
            ledger.settle(reservation, 0, false, clock.instant());
        }

        /**
         * Records what the request cost.
         *
         * @param result the provider's result, or null when its future failed or was cancelled
         */
        public void settle(LanguageModelResult result) {
            if (!reservation.granted()) {
                return;
            }
            if (result != null && ai.epic.minds.runtime.text.PlayerText.hasNonAscii(result.text())
                    && outputReported.compareAndSet(false, true)) {
                logger.warning("Model response contains non-ASCII text; output was not filtered. intent="
                        + intent + " actor=" + actor + " request=" + result.requestId());
            }
            ModelUsage usage = result == null ? ModelUsage.unknown() : result.usage();
            boolean ran = usage.billing() != ModelUsage.Billing.NONE;
            long cost = switch (usage.billing()) {
                case NONE -> 0;
                case MEASURED -> charged.costNanoUsd(usage);
                case UNKNOWN -> reservation.estimateNanoUsd();
            };
            List<SpendTotal> increments = ledger.settle(reservation, cost, ran, clock.instant());
            if (increments.isEmpty()) {
                return;
            }
            if (limits.logUsage()) {
                logger.info(usageLine(result, usage, cost));
            }
            save(increments);
        }

        private String usageLine(LanguageModelResult result, ModelUsage usage, long cost) {
            String outcome = result == null ? "NO_RESULT"
                    : result.status() == LanguageModelResult.Status.UNAVAILABLE && isCode(result.reason())
                    ? "UNAVAILABLE(" + result.reason() + ")" : result.status().name();
            return "Model request: intent=" + kind + " outcome=" + outcome + " ms=" + usage.elapsedMillis()
                    + (usage.billing() == ModelUsage.Billing.MEASURED
                    ? " input=" + usage.inputTokens() + " output=" + usage.outputTokens()
                    + " cache_write=" + usage.cacheWriteTokens() + " cache_read=" + usage.cacheReadTokens()
                    + " cost_usd=" + usd(cost)
                    : " usage=unknown cost_usd=" + usd(cost) + " (charged the reservation)")
                    + " player=" + player.map(UUID::toString).orElse("-") + " actor=" + actor;
        }
    }

    /** Lines describing spend against the caps, for an operator; a player's own lines when one is named. */
    public List<String> describe(Optional<UUID> player) {
        step(Optional.empty()); // An operator's question logs a change of the server's step, as a request does.
        return report(player).lines();
    }

    /** What was spent against the caps now, with a player's own figures when one is named. Changes and logs nothing. */
    public SpendReport report(Optional<UUID> player) {
        Instant now = clock.instant();
        return new SpendReport(now, account(Scope.SERVER, SpendTotal.SERVER_ID, now),
                player.map(id -> account(Scope.PLAYER, id, now)), top(Scope.PLAYER, now), top(Scope.ACTOR, now),
                pacing.enabled() ? Optional.of(pace(now)) : Optional.empty());
    }

    private SpendReport.Account account(Scope scope, UUID id, Instant now) {
        return new SpendReport.Account(id, limits.limit(scope), ledger.usage(scope, id, now),
                ledger.requestsLastMinute(scope, id, now));
    }

    private List<SpendReport.Account> top(Scope scope, Instant now) {
        return ledger.top(scope, TOP_SPENDERS, now).stream().map(spender -> account(scope, spender.getKey(), now)).toList();
    }

    /**
     * Saves pending increments now. The future completes, never exceptionally, once no save is
     * running: everything was saved, or a save failed and its amounts wait for a later attempt.
     */
    public CompletableFuture<Void> flush() {
        CompletableFuture<Void> idle = new CompletableFuture<>();
        synchronized (this) {
            if (!saving && unsaved.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            flushWaiters.add(idle);
        }
        save(List.of());
        return idle;
    }

    private void save(List<SpendTotal> increments) {
        List<SpendTotal> batch;
        synchronized (this) {
            for (SpendTotal increment : increments) {
                long[] sums = unsaved.computeIfAbsent(new SpendKey(increment.scope(), increment.scopeId(),
                        increment.period(), increment.periodStartEpochDay()), ignored -> new long[2]);
                sums[0] += increment.nanoUsd();
                sums[1] += increment.requests();
            }
            if (saving || unsaved.isEmpty()) {
                return;
            }
            saving = true;
            batch = drain();
        }
        submit(batch);
    }

    private void submit(List<SpendTotal> batch) {
        CompletableFuture<Void> saved;
        try {
            saved = Objects.requireNonNull(saver.apply(batch), "save future");
        } catch (RuntimeException failure) {
            saved = CompletableFuture.failedFuture(failure);
        }
        saved.whenComplete((ignored, failure) -> {
            List<SpendTotal> next = null;
            boolean logFailure = false;
            List<CompletableFuture<Void>> idle = List.of();
            synchronized (this) {
                if (failure != null) {
                    // Put the amounts back; the next settlement or flush tries again.
                    for (SpendTotal lost : batch) {
                        long[] sums = unsaved.computeIfAbsent(new SpendKey(lost.scope(), lost.scopeId(), lost.period(),
                                lost.periodStartEpochDay()), key -> new long[2]);
                        sums[0] += lost.nanoUsd();
                        sums[1] += lost.requests();
                    }
                    saving = false;
                    logFailure = !saveFailureLogged;
                    saveFailureLogged = true;
                } else {
                    saveFailureLogged = false;
                    if (unsaved.isEmpty()) {
                        saving = false;
                    } else {
                        next = drain();
                    }
                }
                if (!saving) {
                    idle = List.copyOf(flushWaiters);
                    flushWaiters.clear();
                }
            }
            idle.forEach(waiter -> waiter.complete(null));
            if (logFailure) {
                logger.warning("Spend totals could not be saved (" + failure.getClass().getSimpleName()
                        + "); caps still hold in memory and the save is retried.");
            }
            if (next != null) {
                submit(next);
            }
        });
    }

    private List<SpendTotal> drain() {
        List<SpendTotal> batch = new ArrayList<>(unsaved.size());
        unsaved.forEach((key, sums) -> batch.add(new SpendTotal(key.scope, key.id, key.period, key.periodStart,
                sums[0], sums[1])));
        unsaved.clear();
        return batch;
    }

    private void logRefusal(String code, Optional<UUID> player, UUID actor) {
        long today = SpendLedger.epochDay(clock.instant());
        String scope = code.startsWith("spend_player") ? player.map(UUID::toString).orElse("-")
                : code.startsWith("spend_actor") ? actor.toString() : "server";
        synchronized (this) {
            if (today != refusalsLoggedDay) {
                refusalsLoggedDay = today;
                refusalsLogged.clear();
            }
            if (!refusalsLogged.add(code + "/" + scope)) {
                return;
            }
        }
        logger.warning("Model requests refused by a spend cap (" + code + ") for " + scope
                + "; further refusals by this cap are not logged today.");
    }

    private static boolean isCode(String reason) {
        return reason.matches("[a-z][a-z0-9_]{0,63}");
    }

    private static String usd(long nanoUsd) {
        return SpendRefusal.dollars(nanoUsd, 6);
    }

    private record SpendKey(Scope scope, UUID id, SpendTotal.Period period, long periodStart) {
    }
}
