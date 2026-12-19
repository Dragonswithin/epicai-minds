package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.economy.EconomyService;
import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.core.api.economy.SaleReport;
import ai.epic.core.api.economy.ValueKey;
import ai.epic.core.api.economy.ValueLine;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * This plugin's one meeting with EpicAI-Core's economy service ({@code EpicAiCoreApi.economy()},
 * Core API 2.120): what a resident's talk costs is worked out from Core's numbers, and a telling
 * paid for is counted there as a player's trade.
 *
 * <p>Core owns what things are worth and every setting that scales a price (
 * "Everything in Core"); {@link PaidTalk} still decides what is sold, to whom and for how much.
 * {@link #tariff} reads one snapshot for a turn, so that one turn's prices never mix two of Core's
 * generations, and turns it into a {@link PaidTalk.Tariff}: the eleven factors under
 * {@code economy.factors.minds.} in Core's {@code config.yml}, and the value of
 * {@value #TALK_KEY} against the emerald, which already carries Core's movement and the
 * emerald's money scale. When the snapshot fails, or a factor or either value is missing or no
 * number a price can be made from, the turn gets none and nothing is sold for pay (fail closed);
 * one operator line says so, {@code Talk price: outcome=closed code=<why>}, and another,
 * {@code outcome=open}, when prices come back. Nothing else is logged for a turn.
 *
 * <p>{@link #sold} reports a telling paid for with {@link EconomyService#reportSale}: the player
 * gave that many emeralds and received one {@value #TALK_KEY}, under the id of the Villagers take
 * that paid for it, which Core uses to count a sale once. Only trades with players move Core's
 * values, and a paid telling is one that passes through no Core exchange, so
 * this report is how Core sees it. It leaves one line, {@code Talk sale report: outcome=<counted|
 * repeat|failed> code=<code> player=<uuid>}; a failed report leaves recovery unresolved; successful counted or duplicate reports acknowledge it.
 *
 * <p>Server thread only: Core refuses a report from any other, and the logged state is not shared.
 * Nothing blocks, and a Core failure or exception is never thrown on to the caller.
 */
public final class TalkEconomy {
    /** The key under which Core's catalog values a telling. */
    static final String TALK_KEY = "epicai:talk";
    /** The prefix of this plugin's factors among Core's, after {@code economy.factors.}. */
    static final String FACTORS = "minds.";
    private static final ValueKey TALK = new ValueKey(TALK_KEY);
    private static final ValueKey COIN = new ValueKey(PaidTalk.COIN);
    private static final PluginKey REPORTER = new PluginKey("epicai-minds");

    private final EconomyService economy;
    private final Consumer<String> log;
    /** The code of the last closed state logged, or empty while prices are open. */
    private String closedBecause = "";

    /**
     * @param economy Core's economy service
     * @param log receives the operator lines described above
     */
    public TalkEconomy(EconomyService economy, Consumer<String> log) {
        this.economy = Objects.requireNonNull(economy, "economy");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** What this turn's prices are worked out from, or none when Core cannot give them. */
    public Optional<PaidTalk.Tariff> tariff() {
        String why;
        PaidTalk.Tariff tariff = null;
        try {
            ApiResult<EconomySnapshot> result = economy.snapshot();
            if (!result.succeeded() || result.value().isEmpty()) {
                why = result.code();
            } else {
                EconomySnapshot snapshot = result.value().orElseThrow();
                why = missing(snapshot);
                if (why.isEmpty()) {
                    tariff = tariffOf(snapshot);
                }
            }
        } catch (IllegalArgumentException invalid) {
            why = "factor_unusable";
        } catch (RuntimeException | LinkageError failure) {
            why = "economy_failed";
        }
        note(why);
        return Optional.ofNullable(tariff);
    }

    /** Counts a telling paid for as a player's trade in Core's economy. */
    public boolean sold(UUID buyerId, PaidTalk.Sale sale, java.time.Instant occurredAt) {
        Objects.requireNonNull(buyerId, "buyerId"); Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(sale, "sale");
        String outcome;
        String code;
        boolean acknowledged = false;
        try {
            ApiResult<Boolean> result = economy.reportSale(new SaleReport(sale.requestId(), REPORTER,
                    buyerId, List.of(new ValueLine(COIN, sale.offer().emeralds())),
                    List.of(new ValueLine(TALK, 1)), occurredAt));
            outcome = !result.succeeded() || result.value().isEmpty() ? "failed"
                    : result.value().orElseThrow() ? "counted" : "repeat";
            code = result.code();
            acknowledged = result.succeeded() && result.value().isPresent(); // true=counted, false=already counted.
        } catch (RuntimeException | LinkageError failure) {
            outcome = "failed";
            code = "report_failed";
        }
        write("Talk sale report: outcome=" + outcome + " code=" + code + " player=" + buyerId);
        return acknowledged;
    }

    /** The first factor or value a price needs that the snapshot lacks, as a log code, or empty. */
    private static String missing(EconomySnapshot snapshot) {
        for (String name : factorNames()) {
            if (snapshot.factor(FACTORS + name).isEmpty()) {
                return "factor_missing name=" + FACTORS + name;
            }
        }
        if (snapshot.value(TALK).isEmpty()) {
            return "value_missing key=" + TALK_KEY;
        }
        return snapshot.value(COIN).isEmpty() ? "value_missing key=" + PaidTalk.COIN : "";
    }

    private static PaidTalk.Tariff tariffOf(EconomySnapshot snapshot) {
        Map<Level, Double> bases = new EnumMap<>(Level.class);
        for (Level level : Level.values()) {
            bases.put(level, factor(snapshot, baseName(level)));
        }
        return new PaidTalk.Tariff(bases, factor(snapshot, "talk-tight-fisted-extra"),
                factor(snapshot, "talk-confidence-multiplier"), factor(snapshot, "talk-purse-step-percent"),
                factor(snapshot, "talk-purse-max-coins"), factor(snapshot, "talk-max-price"),
                factor(snapshot, "talk-scale-percent"),
                snapshot.value(TALK).orElseThrow() / snapshot.value(COIN).orElseThrow());
    }

    private static double factor(EconomySnapshot snapshot, String name) {
        OptionalDouble value = snapshot.factor(FACTORS + name);
        return value.orElseThrow();
    }

    /** Every factor a price reads, by its name after {@value #FACTORS}. */
    static List<String> factorNames() {
        List<String> names = new ArrayList<>();
        for (Level level : Level.values()) {
            names.add(baseName(level));
        }
        names.addAll(List.of("talk-tight-fisted-extra", "talk-confidence-multiplier", "talk-purse-step-percent",
                "talk-purse-max-coins", "talk-max-price", "talk-scale-percent"));
        return List.copyOf(names);
    }

    private static String baseName(Level level) {
        return "talk-base-" + level.name().toLowerCase(Locale.ROOT).replace('_', '-') + "-shrewdness";
    }

    /** Logs a change between open and closed prices, and nothing while it stays as it was. */
    private void note(String why) {
        if (why.equals(closedBecause)) {
            return;
        }
        closedBecause = why;
        write(why.isEmpty() ? "Talk price: outcome=open" : "Talk price: outcome=closed code=" + why);
    }

    private void write(String line) {
        try {
            log.accept(line);
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a resident asks.
        }
    }
}
