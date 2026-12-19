package ai.epic.minds.runtime.dialogue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Checks direct, English statements that the resident has goods for sale against the carried
 * sale list Villagers supplied. A statement of stock authorizes no price or exchange. Conditional gifts of carried goods require the owner’s spare quantity for each named item. An actual
 * barter has its own sides and goes to the owner's quote even when an item has no cash listing.
 * This helper reads only immutable turn menus, including the fresh one supplied at publication.
 */
final class SpokenTradeStock {
    private static final String HAVE = "\\bi(?: have got|'ve got| have| carry| am carrying) ";
    private static final String GOODS = "([a-z0-9 ,'’-]{1,140}?)";
    private static final Pattern HAVE_FOR_TRADE = Pattern.compile(HAVE + GOODS + " (?:to (?:sell|trade)|for (?:sale|trade))\\b");
    private static final Pattern CAN_SELL = Pattern.compile(
            "\\bi (?:can|could|will) (?:sell|trade) (?:you )?" + GOODS + "(?= (?:for|if|when|from|to)\\b|[.!?;]|$)");
    private static final Pattern ASKED_STOCK = Pattern.compile(
            "\\bwhat (?:do you (?:sell|trade)|are you (?:selling|trading)|(?:do you have|have you got) (?:for (?:sale|trade)|to (?:sell|trade)))\\b");
    private static final Pattern STOCK_ANSWER = Pattern.compile(HAVE + GOODS + "(?= (?:to (?:trade|sell)|for (?:sale|trade))\\b|[.!?;]|$)");
    private static final Pattern BAG_GIFT = Pattern.compile(HAVE + GOODS
            + " (?:in my (?:bag|pack|pockets?|inventory) )?if you (?:ever )?(?:want|need) (?:it|them|any)\\b");
    private static final Pattern AMOUNT = Pattern.compile("^(" + StatedPrices.NUMBER + ") (.+)$");

    /** A positive availability claim; the quantity is a lower bound when the speaker gave no count. */
    record Claim(Optional<String> itemKey, String noun, int count, String sentence, boolean gift) {
        boolean supported(Optional<ActionMenu> menu) {
            return menu.filter(current -> gift ? current.gives() : current.carriedMerchant()).stream().anyMatch(current ->
                    current.trade().stream().flatMap(prices -> prices.sells().stream())
                            .anyMatch(term -> term.available() >= count && current.carries(term.itemKey()) >= count
                                    && itemKey.map(term.itemKey()::equals)
                                    .orElseGet(() -> ActionMenu.words(term.itemKey()).endsWith(" " + noun))));
        }
    }

    /** Extract direct availability statements. Ordinary possession, refusals and questions make no offer. */
    static List<Claim> claims(String playerWords, String reply, Predicate<String> isItem) {
        List<Claim> claims = new ArrayList<>();
        var possession = ASKED_STOCK.matcher(playerWords.toLowerCase(Locale.ROOT)).find() ? STOCK_ANSWER : HAVE_FOR_TRADE;
        for (String original : reply.split("(?<=[.!?;])")) {
            String sentence = original.toLowerCase(Locale.ROOT).replace('’', '\'');
            if (sentence.stripTrailing().endsWith("?")) {
                continue;
            }
            for (var form : List.of(possession, CAN_SELL, BAG_GIFT)) {
                var match = form.matcher(sentence);
                while (match.find()) {
                    for (String goods : match.group(1).split(",\\s*(?:and )?| and | or ")) {
                        String name = goods.strip().replaceFirst("^(?:some|a few|a little|a bit of|my) ", "");
                        var amount = AMOUNT.matcher(name);
                        boolean counted = amount.matches();
                        int count = counted ? StatedPrices.number(amount.group(1)) : goods.strip().startsWith("a few ") ? 2 : 1;
                        var item = item(counted ? amount.group(2) : name, isItem);
                        if (item.isPresent() || form == BAG_GIFT) {
                            claims.add(new Claim(item, counted ? amount.group(2) : name, count, original.strip(), form == BAG_GIFT));
                        }
                    }
                }
            }
        }
        return List.copyOf(claims);
    }

    static Optional<String> item(String words, Predicate<String> isItem) {
        String key = "minecraft:" + words.replace(' ', '_');
        if (isItem.test(key)) { return Optional.of(key); }
        String singular = key.endsWith("ies") ? key.substring(0, key.length() - 3) + "y"
                : key.endsWith("s") ? key.substring(0, key.length() - 1) : key;
        if (!singular.equals(key) && isItem.test(singular)) { return Optional.of(singular); }
        return Optional.empty();
    }

    private SpokenTradeStock() {}
}
