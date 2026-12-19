package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ResidentExchange;
import java.util.Locale;
import java.util.regex.Pattern;

/** Keeps a resident's exchange distinct from a shop. Applies only to their own trade or unsupported premises. */
public final class ResidentTradeSpeech {
    private static final String SHOP = "(?:store|shop|storefront)";
    private static final String OUR_SHOP = "(?:(?:my|our) (?:village )?|the village(?:'s)? )" + SHOP;
    private static final Pattern PREMISE = Pattern.compile("(?i)\\b(?:" + OUR_SHOP
            + "|i(?: own| run| operate) (?:a|the|this|my) (?:village )?" + "(?:shop|store|bakery)|i(?: am|['’]m) (?:the |your |a )?shopkeeper)\\b");
    private static final Pattern GOODS_QUESTION = Pattern.compile("(?i)\\b(?:trade|trades|swap|offer|stock|price|buy|sell|sale|trading|selling|buying|emeralds?|diamonds?)\\b");
    private static final Pattern GIVES = Pattern.compile("(?i)\\b(I(?:'ll|'d| can| could| will| would)?) sell\\b");
    private static final Pattern TAKES = Pattern.compile("(?i)\\b(I(?:'ll|'d| can| could| will| would)?) buy\\b");
    private static final Pattern CLAIMED_SOURCE = Pattern.compile(
            "(?i)\\b(?:i(?:['’]d|['’]ll| can| could| would| will)? (?:get|fetch|bring|take|source)|(?:they|those|it) (?:come[s]?|came))\\b"
            + "[^.!?]*\\bfrom the (?:village )?(?:shop|store|storehouse)\\b");
    private static final Pattern LEADING_SHOP = Pattern.compile("(?i)^at " + OUR_SHOP + ",\\s*");
    private static final Pattern SOURCE_SHOP = Pattern.compile("(?i)\\s+(?:from|at) " + OUR_SHOP + "\\b");
    private static final Pattern ELSEWHERE = Pattern.compile("(?i)\\b(?:guild|player|(?!village['’]s)[a-z]+['’]s) (?:shop|store)\\b");
    private static final Pattern OTHER_COST = Pattern.compile("(?i)\\b(?:hire|wages?|pay me to|information|secret|tell you about|tell you of)\\b");
    private static final Pattern SPEECH = Pattern.compile("[^.!?]+[.!?]*");

    private ResidentTradeSpeech() { }

    /** A completed bargain may be voiced and remembered only as that bargain. */
    public static boolean speaksOfTrade(ResidentExchange exchange) {
        return exchange.lines().stream().noneMatch(line -> MerchantSale.retailTerms(line.text().toLowerCase(Locale.ROOT)));
    }

    /** The normal no-action path. No offer, permission, price or inventory is inferred from the player's wording. */
    static String discussed(String input, String reply) {
        boolean trade = GOODS_QUESTION.matcher(input).find();
        var sentences = SPEECH.matcher(reply);
        StringBuilder result = new StringBuilder();
        boolean changed = false;
        boolean missingSource = false;
        while (sentences.find()) {
            String sentence = sentences.group().strip();
            if (ELSEWHERE.matcher(sentence).find() || OTHER_COST.matcher(sentence).find()) {
                result.append(sentence).append(' ');
                continue;
            }
            if (CLAIMED_SOURCE.matcher(sentence).find()) {
                changed = true;
                missingSource = true;
                continue;
            }
            String words = sentence;
            if (trade || PREMISE.matcher(words).find()) {
                words = LEADING_SHOP.matcher(words).replaceFirst("");
                words = SOURCE_SHOP.matcher(words).replaceAll("");
                words = GIVES.matcher(words).replaceAll("$1 trade");
                words = TAKES.matcher(words).replaceAll("$1 take");
                words = words.replaceAll("(?i)\\bfor sale\\b", "for trade");
                // A remaining first-person or village storefront claim has no supporting owner evidence.
                if (PREMISE.matcher(words).find()) { words = ""; }
            }
            if (!words.equals(sentence)) {
                changed = true;
                if (!words.isEmpty()) { words = Character.toUpperCase(words.charAt(0)) + words.substring(1); }
            }
            if (!words.isEmpty()) { result.append(words).append(' '); }
        }
        if (!changed) { return reply; }
        String spoken = result.toString().strip();
        if (!spoken.isEmpty()) { return spoken; }
        return missingSource ? "I can't confirm where those would come from." : "We can talk about a trade.";
    }
}
