package ai.epic.minds.tools;

import ai.epic.minds.runtime.budget.SpendPacing;
import ai.epic.minds.runtime.budget.SpendReport;
import ai.epic.minds.runtime.villagers.RosterResident;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Words the {@code spend} answer: a {@link SpendReport}, the report {@code /minds usage} prints, as
 * numbers in US dollars beside the caps they count against. Pure.
 */
final class SpendAnswer {
    private static final double NANO_USD_PER_MICRO_USD = 1_000.0;
    private static final double MICRO_USD_PER_USD = 1_000_000.0;

    private SpendAnswer() {
    }

    /**
     * @param players the name of a player who is online; empty for any other
     * @param residents the resident in a Core actor's slot now; empty when Villagers names none
     * @param unnamed why Villagers names no resident at all; empty while it does
     */
    static Map<String, Object> of(SpendReport report, Function<UUID, Optional<String>> players,
                                  Function<UUID, Optional<RosterResident>> residents, Optional<String> unnamed) {
        LocalDate day = LocalDate.ofInstant(report.at(), ZoneOffset.UTC);
        Map<String, Object> answer = ToolJson.object(
                "utcDay", day.toString(),
                "utcMonth", YearMonth.from(day).toString(),
                "server", account(report.server()));
        report.player().ifPresent(named -> answer.put("player", player(named, players)));
        answer.put("topPlayersThisMonth", report.topPlayers().stream().map(top -> player(top, players)).toList());
        answer.put("topResidentsThisMonth", report.topActors().stream().map(top -> resident(top, residents)).toList());
        answer.put("pacing", report.pacing().map(SpendAnswer::pacing).orElseGet(() -> ToolJson.object("enabled", false,
                "note", "budget.pacing.enabled is false; only the caps above apply.")));
        answer.put("note", "Players who are offline have no name here. " + unnamed
                .map(code -> "Residents have none either, because EpicAI-Villagers names none now (" + code + ").")
                .orElse("A resident's name is that of whoever holds the actor now."));
        return answer;
    }

    private static Map<String, Object> player(SpendReport.Account account, Function<UUID, Optional<String>> players) {
        Map<String, Object> row = ToolJson.object("playerId", account.id().toString(),
                "name", players.apply(account.id()).orElse(null));
        row.putAll(account(account));
        return row;
    }

    private static Map<String, Object> resident(SpendReport.Account account,
                                                Function<UUID, Optional<RosterResident>> residents) {
        Optional<RosterResident> known = residents.apply(account.id());
        Map<String, Object> row = ToolJson.object("actorId", account.id().toString(),
                "characterId", known.map(resident -> resident.characterId().toString()).orElse(null),
                "name", known.map(RosterResident::name).orElse(null));
        row.putAll(account(account));
        return row;
    }

    private static Map<String, Object> account(SpendReport.Account account) {
        return ToolJson.object(
                "spentTodayUsd", usd(account.usage().spentDayNanoUsd()),
                "dailyCapUsd", usd(account.limit().dailyNanoUsd()),
                "spentThisMonthUsd", usd(account.usage().spentMonthNanoUsd()),
                "monthlyCapUsd", usd(account.limit().monthlyNanoUsd()),
                "heldForRunningRequestsUsd", usd(account.usage().reservedNanoUsd()),
                "requestsToday", account.usage().requestsDay(),
                "requestsThisMonth", account.usage().requestsMonth(),
                "requestsLastMinute", account.requestsLastMinute(),
                "requestsPerMinuteCap", account.limit().requestsPerMinute());
    }

    private static Map<String, Object> pacing(SpendReport.Pace pace) {
        Map<String, Object> answer = ToolJson.object(
                "enabled", true,
                "monthBudgetUsd", usd(pace.budgetNanoUsd()),
                "leftThisMonthUsd", usd(pace.leftNanoUsd()),
                "allowedTodayUsd", usd(pace.allowanceNanoUsd()),
                "spentTodayUsd", usd(pace.spentTodayNanoUsd()),
                "projectedMonthEndUsd", usd(pace.projectedMonthNanoUsd()),
                "activePlayers", pace.activePlayers(),
                "pace", Double.isFinite(pace.pace()) ? Math.round(pace.pace() * 100) / 100.0 : null,
                "step", pace.step(),
                "highestStep", SpendPacing.REFUSE,
                "stepMeaning", step(pace.step()));
        if (!Double.isFinite(pace.pace())) {
            answer.put("paceNote", "No pace can be given: something was spent on a day that allows nothing.");
        }
        return answer;
    }

    private static String step(int step) {
        return switch (step) {
            case 0 -> "On pace: nothing is held back.";
            case SpendPacing.UNASKED -> "Nothing is sent that no player's line asked for, such as residents' talk with each other.";
            case SpendPacing.MEMORY -> "As step 1, and memories are written less often.";
            case SpendPacing.LENGTH -> "As step 2, and prompts are smaller.";
            case SpendPacing.RATE -> "As step 3, and each player's requests a minute are halved.";
            default -> "Today's allowance is spent, so requests are refused until the next UTC day.";
        };
    }

    /** Dollars to the millionth; the ledger counts in thousandths of that. */
    private static double usd(long nanoUsd) {
        return Math.round(nanoUsd / NANO_USD_PER_MICRO_USD) / MICRO_USD_PER_USD;
    }
}
