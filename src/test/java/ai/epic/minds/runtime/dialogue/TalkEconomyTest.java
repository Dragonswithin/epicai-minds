package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.economy.EconomyService;
import ai.epic.core.api.economy.EconomySnapshot;
import ai.epic.core.api.economy.SaleReport;
import ai.epic.core.api.economy.ValueEntry;
import ai.epic.core.api.economy.ValueKey;
import ai.epic.core.api.economy.ValueLine;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link TalkEconomy} against a stand-in for EpicAI-Core's economy service: that a turn's
 * tariff is Core's shipped {@code economy.factors.minds.*} and the worth of talk against an
 * emerald, which at base price talk exactly as before; that a moved value or money scale moves it;
 * that a failed snapshot, a missing factor or a missing value closes the market, logged once and
 * once more when prices return; and that a telling paid for is reported as the player's emeralds
 * for one {@code epicai:talk}, under the take's request id, with one log line however Core
 * answers. No Core runs, nothing is paid and no model is asked.
 */
final class TalkEconomyTest {
    private static final Instant NOON = Instant.parse("2026-11-14T12:00:00Z");
    private static final ValueKey TALK = new ValueKey("epicai:talk");
    private static final ValueKey EMERALD = new ValueKey("minecraft:emerald");
    private static final ValueKey DIAMOND = new ValueKey("minecraft:diamond");

    private final List<String> log = new ArrayList<>();
    private final Core core = new Core();
    private final TalkEconomy economy = new TalkEconomy(core, log::add);

    @Test
    void coresShippedSettingsAtBaseGiveTheTariffTalkWasPricedByBefore() {
        assertEquals(Optional.of(TalkTariffs.shipped()), economy.tariff());
        assertEquals(List.of(), log, "nothing is logged while prices are open");
        assertEquals(11, TalkEconomy.factorNames().size(), "eleven factors, each read");
    }

    @Test
    void whatTalkIsWorthAgainstAnEmeraldAndTheScaleComeFromCore() {
        core.values.put(TALK, 1.0); // Talk has come to be worth twice what it was at base.
        core.factors.put("minds.talk-scale-percent", 400.0);
        PaidTalk.Tariff tariff = economy.tariff().orElseThrow();
        assertEquals(2.0, tariff.talkPerEmerald());
        assertEquals(400.0, tariff.scalePercent());
        core.values.put(EMERALD, 1.0); // And the emerald too: its money scale doubled.
        assertEquals(1.0, economy.tariff().orElseThrow().talkPerEmerald());
    }

    @Test
    void withoutCoresNumbersNothingIsForPayAndTheOperatorIsToldOnce() {
        core.factors.remove("minds.talk-purse-step-percent");
        assertEquals(Optional.empty(), economy.tariff());
        assertEquals(Optional.empty(), economy.tariff());
        assertEquals(List.of("Talk price: outcome=closed code=factor_missing name=minds.talk-purse-step-percent"), log);

        core.factors.put("minds.talk-purse-step-percent", 6.25);
        core.values.remove(TALK);
        assertEquals(Optional.empty(), economy.tariff());
        core.values.put(TALK, 0.5);
        core.failing = true;
        assertEquals(Optional.empty(), economy.tariff());
        core.failing = false;
        core.factors.put("minds.talk-max-price", 100.0); // Out of what one hand-over can ask.
        assertEquals(Optional.empty(), economy.tariff());
        core.factors.put("minds.talk-max-price", 64.0);
        assertTrue(economy.tariff().isPresent());
        assertEquals(List.of("Talk price: outcome=closed code=factor_missing name=minds.talk-purse-step-percent",
                "Talk price: outcome=closed code=value_missing key=epicai:talk",
                "Talk price: outcome=closed code=economy_unavailable",
                "Talk price: outcome=closed code=factor_unusable",
                "Talk price: outcome=open"), log);
    }

    @Test
    void aTellingPaidForIsReportedAsTheEmeraldsGivenForOneTalkUnderTheTakesId() {
        UUID take = UUID.fromString("5b0d3c35-6f26-4a7e-9f7c-0d3a4b55a001");
        DialogueTarget target = new DialogueTarget(new UUID(1, 1), new UUID(1, 2), new UUID(1, 3), new UUID(1, 4),
                "Sam", "Benedict");
        PaidTalk.Sale sale = new PaidTalk.Sale(take, new PaidTalk.Offer(new UUID(1, 5), "Ana", 2, 3, java.time.Instant.EPOCH));

        assertTrue(economy.sold(target.playerId(), sale, NOON), "Counted even while movement is off");
        assertTrue(economy.sold(target.playerId(), sale, NOON), "Duplicate ID is an acknowledgement, not a refused sale");
        core.failing = true;
        assertFalse(economy.sold(target.playerId(), sale, NOON), "Unknown reporting does not acknowledge recovery");

        SaleReport report = core.reports.getFirst();
        assertEquals(take, report.reportId());
        assertEquals("epicai-minds", report.reporter().value());
        assertEquals(target.playerId(), report.player());
        assertEquals(List.of(new ValueLine(EMERALD, 3)), report.playerGave());
        assertEquals(List.of(new ValueLine(TALK, 1)), report.playerReceived());
        assertEquals(NOON, report.at());
        assertEquals(List.of("Talk sale report: outcome=counted code=ok player=" + target.playerId(),
                "Talk sale report: outcome=repeat code=ok player=" + target.playerId(),
                "Talk sale report: outcome=failed code=economy_unavailable player=" + target.playerId()), log);
    }

    /** Core's economy as shipped, at base, with movement off; a test may take things out of it. */
    private static final class Core implements EconomyService {
        final Map<ValueKey, Double> values = new HashMap<>(Map.of(TALK, 0.5, EMERALD, 0.5, DIAMOND, 1.0));
        final Map<String, Double> factors = new HashMap<>(Map.ofEntries(
                Map.entry("minds.talk-scale-percent", 100.0),
                Map.entry("minds.talk-base-very-low-shrewdness", 1.0),
                Map.entry("minds.talk-base-low-shrewdness", 1.0),
                Map.entry("minds.talk-base-middle-shrewdness", 2.0),
                Map.entry("minds.talk-base-high-shrewdness", 3.0),
                Map.entry("minds.talk-base-very-high-shrewdness", 4.0),
                Map.entry("minds.talk-tight-fisted-extra", 1.0),
                Map.entry("minds.talk-confidence-multiplier", 2.0),
                Map.entry("minds.talk-purse-step-percent", 6.25),
                Map.entry("minds.talk-purse-max-coins", 64.0),
                Map.entry("minds.talk-max-price", 64.0),
                Map.entry("villagers.need-factor", 1.5)));
        final List<SaleReport> reports = new ArrayList<>();
        boolean failing;

        @Override
        public ApiResult<EconomySnapshot> snapshot() {
            if (failing) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "economy_unavailable", "No catalog adopted.");
            }
            Map<ValueKey, ValueEntry> entries = new HashMap<>();
            values.forEach((key, perOne) -> entries.put(key, new ValueEntry(key, 64, perOne * 64, 1.0, perOne)));
            return ApiResult.success(new EconomySnapshot(1, NOON, false, List.of(DIAMOND, EMERALD), entries, factors));
        }

        @Override
        public ApiResult<Boolean> reportSale(SaleReport report) {
            if (failing) {
                return ApiResult.failure(ApiOutcome.UNAVAILABLE, "economy_unavailable", "No catalog adopted.");
            }
            boolean fresh = reports.stream().noneMatch(seen -> seen.reportId().equals(report.reportId()));
            reports.add(report);
            return ApiResult.success(fresh);
        }
    }
}
