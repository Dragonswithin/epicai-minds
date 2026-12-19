package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Final spoken direction comes from the same accepted proposal as the native recipe, for any player wording. */
final class SpokenMerchantBill {
    private static final Pattern EXTRA_TERMS = Pattern.compile(
            "\\b(?:plus|extra fee|surcharge|additional charge|already paid|already traded|payment received|deal is done)\\b"
            + "|\\b(?:i|you)(?:'ll| will| can| would|'d| must) (?:give|pay|take|hand|receive|owe)\\b");

    private SpokenMerchantBill() { }

    static String checked(String words, ProposedAction bill) {
        var mentioned = Stream.concat(bill.gives().stream(), bill.asks().stream())
                .map(line -> noun(ActionMenu.words(line.item())))
                .collect(Collectors.joining("|", "\\b(?:", ")\\b"));
        Pattern item = Pattern.compile(mentioned);
        String gives = lots(bill.gives());
        String asks = lots(bill.asks());
        String give = "i(?:'ll| will| can| could| would|'d) (?:give you|get you|trade you|offer you|show you|offer|trade|spare)";
        var oriented = Pattern.compile("(?:(?:aye|yes|sure|all right|certainly)[, ]+)?(?:"
                + "(?:" + give + " )?" + gives + " for (?:(?:your|the) )?" + asks + "(?: you offered)?"
                + "|(?:give|hand) me " + asks + " and " + give + " " + gives
                + "|" + gives + " from me for " + asks + " from you"
                + "|(?:you(?:'ll| will| can) get|you get) " + gives + " (?:for|if you give me) " + asks
                + "|(?:i(?:'ll| will| can|'d) take|i want) " + asks + " for " + gives + ")[.!]?");
        boolean statesTerms = false;
        for (String sentence : words.toLowerCase(Locale.ROOT).replace('’', '\'').split("(?<=[.!?])\\s+")) {
            if (!item.matcher(sentence).find()) {
                if (EXTRA_TERMS.matcher(sentence).find()) { return offer(bill); }
                continue;
            }
            if (!oriented.matcher(sentence.strip()).matches()) { return offer(bill); }
            statesTerms = true;
        }
        return statesTerms ? words : offer(bill);
    }

    private static String offer(ProposedAction bill) {
        String lead = bill.action().equals("sell_from_store") ? "I can get you " : "I can offer ";
        return lead + MerchantSale.items(bill.gives()) + " for " + MerchantSale.items(bill.asks()) + ".";
    }

    private static String lots(List<ProposedAction.Item> lines) {
        return lines.stream().map(line -> "(?:" + line.count() + "|" + Pattern.quote(StatedPrices.written("one", line.count()))
                + (line.count() == 1 ? "|an?" : "") + ") " + noun(ActionMenu.words(line.item())))
                .collect(Collectors.joining(" and "));
    }

    private static String noun(String name) {
        String plural = MerchantSale.label(2, name).substring(2);
        return "(?:" + Pattern.quote(name) + "|" + Pattern.quote(plural) + ")";
    }
}
