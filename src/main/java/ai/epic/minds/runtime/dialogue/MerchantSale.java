package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Keeps a resident's published words and native carried or village Store offer on the same terms.
 * The caller supplies only the current price list belonging to that proposal's stock source.
 * The price is for a whole owner-listed lot. Only a positive, unambiguous request for
 * those terms can repair a mistaken proposal to that listing. A different negotiation
 * stays a spoken counteroffer until the visitor actually asks for its terms. A visitor's exact
 * bill that a stock source lists is proposed as that listing ({@link #requestedListing}).
 * This pure check neither judges a bill nor opens a window; Villagers supplies both.
 */
final class MerchantSale {
    private static final Pattern LISTED = Pattern.compile("\\b(?:current|listed|catalog|advertised|quoted|usual|asking) (?:price|rate)\\b");
    private static final Pattern WANTS = Pattern.compile("\\b(?:offer me|show me|sell me|trade me|swap me|i(?:'d like| want| would like) to buy|i'll buy|let me buy"
            + "|(?:could|can|may) i (?:have|get|take))\\b");
    private static final Pattern NEGATIVE = Pattern.compile("\\b(?:not|never|don't|won't|instead of|rather than|except|unless|or|and|plus|each|apiece|per)\\b");
    private static final Pattern CANCELLED = Pattern.compile("\\b(?:(?:don['’]t|do not|never) (?:want to |want you to )?(?:sell|buy|trade|swap|offer|show)|i (?:won't|will not) (?:take|trade|buy))\\b");
    private static final Pattern DECLINES = Pattern.compile("\\bi (?:won't|will not|can't|cannot|don't want to) (?:sell|buy|trade|offer|part)\\b|\\bi(?:'d| would) (?:rather|like to|prefer to) keep\\b");
    private static final Pattern SETTLED = Pattern.compile("\\b(?:you(?:'ve| have| already)? (?:paid|bought|purchased)|i(?:'ve| have| already)? (?:sold|taken your|received your)|payment received|i took your|sale is (?:done|complete))\\b");
    private static final Pattern COUNTER = Pattern.compile("\\b(?:counteroffer|counter-offer|instead|unless|won't|wouldn't|would not|can't|cannot|not willing|i'd (?:want|need|rather)|i would (?:want|need|rather))\\b");

    private static final Pattern SHARED_SOURCE = Pattern.compile(
            "\\b(?:from (?:the |your )?(?:village )?store(?:house)?|store(?:house)? stock|(?:village(?:'s)?|shared|communal) (?:stock|supplies|stores|goods)|what the village can spare)\\b");
    private static final Pattern CARRIED_SOURCE = Pattern.compile("\\b(?:what you carry|your (?:own|carried) (?:stock|goods|supplies)|what you're carrying)\\b");
    private static final Pattern RETAIL = Pattern.compile(
            "\\b(?:sell|sells|selling|sold|buy|buys|buying|bought|purchase|purchases|sale|shopkeeper|storefront|storehouse|(?:the|our|my|this|village) (?:village )?(?:shop|store))\\b");
    private static final Pattern LEGACY_STORE = Pattern.compile("\\bstore(?:house)?(?:['’]s)?\\b");
    private static final Pattern OTHER_SHOP = Pattern.compile("\\b(?:guild|player|(?!village['’]s)[a-z]+['’]s) (?:shop|store)\\b");
    private static final Pattern OWN_RETAIL = Pattern.compile("\\b(?:my shop|my store|for sale|i(?:'ll|'d| can| could| will| would)? (?:buy|sell))\\b");
    private static final Pattern PERSONAL_STOCK = Pattern.compile(
            "\\b(?:counter|stall|my stock|i (?:have|carry|own|sell from my)|i've got)\\b");

    /** What a resident says when its owner refuses the bill it proposed; no terms, no reason it cannot vouch for. */
    static final String REFUSED_BILL = "I can't make that trade just now.";

    static boolean namesSharedSource(String lower) {
        return SHARED_SOURCE.matcher(lower).find() || !OTHER_SHOP.matcher(lower).find() && LEGACY_STORE.matcher(lower).find();
    }

    /** A proposed counter may be checked with the owner without being opened. */
    record Offer(String words, Optional<ProposedAction> action, Optional<ProposedAction> judge, boolean ownerTermsOnly) {
        Offer(String words, Optional<ProposedAction> action, Optional<ProposedAction> judge) {
            this(words, action, judge, false);
        }
    }

    static Offer checked(String input, String reply, ProposedAction proposal, ActionMenu menu) {

        String text = input.toLowerCase(Locale.ROOT).replace('’', '\'');
        boolean store = proposal.action().equals("sell_from_store");
        Prices prices = (store ? menu.errands().store() : menu.trade()).orElseThrow();
        boolean currentPrice = LISTED.matcher(text).find();
        boolean asksShared = SHARED_SOURCE.matcher(text).find();
        boolean asksCarried = CARRIED_SOURCE.matcher(text).find();
        if (CANCELLED.matcher(text).find()) {
            return new Offer("All right, we'll leave it there.", Optional.empty(), Optional.empty());
        }
        if ((store && asksCarried) || (!store && asksShared)) {
            return new Offer("", Optional.empty(), Optional.empty());
        }
        String residentWords = reply.toLowerCase(Locale.ROOT).replace('’', '\'');
        if (DECLINES.matcher(residentWords).find()) {
            String refusal = refusal(reply);
            return new Offer(refusal, Optional.empty(), Optional.empty());
        }
        boolean unsupportedSource = retailTerms(residentWords) || store && PERSONAL_STOCK.matcher(residentWords).find();
        String offer = store ? "I can get you " : "I can offer ";
        String proposedWords = unsupportedSource && !proposal.gives().isEmpty() && !proposal.asks().isEmpty()
                ? offer + items(proposal.gives()) + " for " + tender(proposal) + "." : reply;
        var unchanged = new Offer(proposedWords, Optional.of(proposal), Optional.of(proposal));
        if (proposal.gives().size() != 1) { return currentPrice || store ? new Offer("", Optional.empty(), Optional.empty()) : unchanged; }
        var result = proposal.gives().getFirst();
        var listed = prices.sells().stream().filter(line -> named(result, line.itemKey())).findFirst();
        if (listed.isEmpty()) { return currentPrice || store ? new Offer("", Optional.empty(), Optional.empty()) : unchanged; } // Buying from the visitor or a barter outside this listing.
        Terms unit = listed.orElseThrow();
        String item = ActionMenu.words(unit.itemKey()), currency = ActionMenu.words(prices.currencyKey());
        if (WANTS.matcher(text).find() && (countedAmount(text, item).results().limit(2).count() > 1
                || countedAmount(text, currency).results().limit(2).count() > 1)) {
            return new Offer("What exact amounts did you have in mind?", Optional.empty(), Optional.empty());
        }
        var askedGoods = amount(text, item);
        var askedPayment = amount(text, currency);
        boolean specified = WANTS.matcher(text).find() && !NEGATIVE.matcher(text).find()
                && askedGoods.filter(count -> count == result.count()).isPresent();
        boolean singlePrice = proposal.asks().size() == 1 && named(proposal.asks().getFirst(), prices.currencyKey());
        if (!singlePrice) {
            if (store) {
                String goods = label(result.count(), item);
                String price = tender(proposal);
                boolean requested = !currentPrice && WANTS.matcher(text).find() && askedGoods.filter(n -> n == result.count()).isPresent()
                        && namesTender(text, proposal);
                if (requested) {
                    return new Offer("I can offer " + goods + " for " + price + ".", Optional.of(proposal), Optional.of(proposal), true);
                }
                return counter(proposal, item);
            }
            if (currentPrice || askedPayment.isPresent()) {
                return counter(proposal, item); // Never append unasked currency or goods to a named cash price.
            }
            return unchanged;
        }
        int proposedPrice = proposal.asks().getFirst().count();
        long numerator = (long) result.count() * unit.currency();
        boolean wholeLot = result.count() % unit.items() == 0 && result.count() <= unit.available();
        long listPrice = numerator / unit.items();
        boolean exactCatalog = specified && wholeLot && (currentPrice || proposedPrice == listPrice)
                && askedPayment.filter(n -> n == listPrice).isPresent() && listPrice <= ProposedAction.MAX_COUNT;
        if (store && (!wholeLot || listPrice > ProposedAction.MAX_COUNT)) {
            return new Offer("", Optional.empty(), Optional.empty());
        }
        boolean alternate = COUNTER.matcher(reply.toLowerCase(Locale.ROOT).replace('’', '\'')).find();
        if (exactCatalog && !alternate) {
            var correct = new ProposedAction(proposal.action(), "", "", proposal.gives(),
                    List.of(new ProposedAction.Item(currency, (int) listPrice)));
            String terms = label(result.count(), item) + " for " + label((int) listPrice, currency);
            // The native offer may be accepted later. Never narrate a purchase from the price alone.
            boolean complete = amount(residentWords, item).filter(n -> n == result.count()).isPresent()
                    && amount(residentWords, currency).filter(n -> n == listPrice).isPresent();
            boolean safeWords = (!store || complete) && !unsupportedSource && proposedPrice == listPrice && safeListedWords(residentWords, item, result.count(), currency, unit, (int) listPrice);
            return new Offer(safeWords ? reply : offer + terms + ".", Optional.of(correct), Optional.of(correct));
        }
        boolean requestedBill = specified && askedPayment.filter(n -> n == proposedPrice).isPresent() && !currentPrice;
        boolean wrongBid = askedPayment.filter(n -> n != proposedPrice).isPresent() || askedGoods.filter(n -> n != result.count()).isPresent();
        boolean premium = (long) proposedPrice * unit.items() > numerator;
        // A bill that is exactly what the visitor asked, at or under the listed price, is no counteroffer
        // whatever hedging words the reply used: on the test server "Could I have 1 chest for 1 emerald?" drew
        // "My counteroffer is 1 chest for 1 emerald." and no window (2026-11-22).
        boolean askedExactly = !NEGATIVE.matcher(text).find() && askedGoods.filter(n -> n == result.count()).isPresent()
                && askedPayment.filter(n -> n == proposedPrice).isPresent();
        if (askedExactly && wholeLot && !premium) {
            return new Offer(offer + label(result.count(), item) + " for " + tender(proposal) + ".",
                    Optional.of(proposal), Optional.of(proposal), true);
        }
        if (alternate || wrongBid || (currentPrice && !specified) || (premium && !requestedBill)) { return counter(proposal, item); }
        if (store && requestedBill && premium) {
            return new Offer("I can show you " + label(result.count(), item) + " for the " + label(proposedPrice, currency)
                    + " you offered.", Optional.of(proposal), Optional.of(proposal), true);
        }
        if (unsupportedSource || store && !safeListedWords(residentWords, item, result.count(), currency, unit, proposedPrice)) {
            return new Offer(offer + label(result.count(), item) + " for " + tender(proposal) + ".",
                    Optional.of(proposal), Optional.of(proposal), true);
        }
        return store ? new Offer(reply, Optional.of(proposal), Optional.of(proposal)) : unchanged;
    }

    /**
     * The listing that fills the visitor's exact bill when the proposal offers that good in another amount.
     * A visitor who names one amount of one listed good and one amount of the currency has stated a
     * whole bill. When a stock source lists exactly that amount at exactly that price as whole spare
     * lots, and the proposal gives only that good in a different amount, that listing is what is
     * proposed, from the proposal's own source first and then the other. A merchant action that names
     * no goods and no price at all is filled the same way. Another good, several goods,
     * or the requested amount at another price are the resident's own counter and are left alone, as
     * are a resident that declined, a visitor who cancelled, hedged or named the other source, and a
     * source whose native window or prices changed since the turn was composed. Nothing here judges
     * the bill; the owner still does.
     */
    static Optional<ProposedAction> requestedListing(String input, String reply, ProposedAction proposal,
                                                     ActionMenu captured, ActionMenu current) {
        boolean store = proposal.action().equals("sell_from_store");
        // A merchant action with no goods and no price names nothing to counter with; only the listing can fill it.
        boolean blank = proposal.gives().isEmpty() && proposal.asks().isEmpty();
        if (!store && !proposal.action().equals("trade") || !blank && proposal.gives().size() != 1) { return Optional.empty(); }
        var offered = blank ? null : proposal.gives().getFirst();
        String text = input.toLowerCase(Locale.ROOT).replace('\u2019', '\'');
        if (CANCELLED.matcher(text).find() || NEGATIVE.matcher(text).find()
                || DECLINES.matcher(reply.toLowerCase(Locale.ROOT).replace('\u2019', '\'')).find()) { return Optional.empty(); }
        for (boolean fromStore : store ? new boolean[] {true, false} : new boolean[] {false, true}) {
            ActionMenu.PriceFamily family = fromStore ? ActionMenu.PriceFamily.STORE : ActionMenu.PriceFamily.TRADE;
            boolean open = fromStore ? captured.storeMerchant() && current.storeMerchant()
                    : captured.carriedMerchant() && current.carriedMerchant();
            Optional<Prices> list = fromStore ? current.errands().store() : current.trade();
            if (!open || list.isEmpty() || (fromStore ? CARRIED_SOURCE : SHARED_SOURCE).matcher(text).find()
                    || !ActionMenu.samePrices(Optional.of(captured), Optional.of(current), java.util.Set.of(family))) { continue; }
            String currency = ActionMenu.words(list.orElseThrow().currencyKey());
            var payment = amount(text, currency);
            if (payment.isEmpty()) { continue; }
            for (Terms lot : list.orElseThrow().sells()) {
                String item = ActionMenu.words(lot.itemKey());
                var goods = amount(text, item);
                if (goods.isEmpty() || !fills(lot, goods.orElseThrow(), payment.orElseThrow())) { continue; }
                // The same good in another amount is a mistake to mend. Another good, or the requested
                // amount at another price, is the resident's own counter and stays one.
                if (!blank && (!named(offered, lot.itemKey()) || offered.count() == goods.orElseThrow())) { return Optional.empty(); }
                return Optional.of(new ProposedAction(fromStore ? "sell_from_store" : "trade", "", "",
                        List.of(new ProposedAction.Item(item, goods.orElseThrow())),
                        List.of(new ProposedAction.Item(currency, payment.orElseThrow()))));
            }
        }
        return Optional.empty();
    }

    /** The owner's listing of a proposal's first good in its own stock source, for an operator's log line; no words of anyone's. */
    static String listing(ProposedAction proposal, ActionMenu menu) {
        Optional<Prices> prices = proposal.action().equals("sell_from_store") ? menu.errands().store() : menu.trade();
        if (prices.isEmpty() || proposal.gives().isEmpty()) { return "none"; }
        return prices.orElseThrow().currencyKey() + ":" + prices.orElseThrow().sells().stream()
                .filter(line -> named(proposal.gives().getFirst(), line.itemKey())).findFirst()
                .map(line -> line.itemKey() + ":" + line.items() + "/" + line.currency() + "/" + line.available()).orElse("unlisted");
    }

    /** The plain words for a listing proposed by {@link #requestedListing}. */
    static String listingWords(ProposedAction listing) {
        return (listing.action().equals("sell_from_store") ? "I can get you " : "I can offer ")
                + items(listing.gives()) + " for " + tender(listing) + ".";
    }

    private static boolean fills(Terms lot, int goods, int payment) {
        return goods > 0 && goods <= ProposedAction.MAX_COUNT && goods % lot.items() == 0 && goods <= lot.available()
                && (long) goods / lot.items() * lot.currency() == payment;
    }

    /** Shopping words in the player's input and separately named Guild/player shops remain ordinary English. */
    static boolean retailTerms(String words) {
        for (String sentence : words.split("(?<=[.!?])\\s+")) {
            if (RETAIL.matcher(sentence).find()
                    && (!OTHER_SHOP.matcher(sentence).find() || OWN_RETAIL.matcher(sentence).find())) { return true; }
        }
        return false;
    }

    static String refusal(String words) {
        return retailTerms(words.toLowerCase(Locale.ROOT)) ? "I can't make that trade." : words;
    }

    private static boolean safeListedWords(String text, String item, int quantity, String currency, Terms unit, int total) {
        if (SETTLED.matcher(text).find() || amount(text, item).filter(n -> n != quantity).isPresent()) { return false; }
        if (!text.contains(currency)) { return true; }
        var money = Pattern.compile("\\b(" + StatedPrices.NUMBER + ")\\s+" + Pattern.quote(currency) + "s?\\b").matcher(text);
        boolean seen = false;
        while (money.find()) {
            if (StatedPrices.number(money.group(1)) != total) { return false; }
            seen = true;
        }
        return seen && (unit.items() == 1 || !Pattern.compile("\\b(?:each|apiece|per)\\b").matcher(text).find());
    }

    private static Offer counter(ProposedAction proposal, String item) {
        return new Offer("My counteroffer is " + label(proposal.gives().getFirst().count(), item) + " for " + tender(proposal) + ".",
                Optional.empty(), Optional.of(proposal), true);
    }

    private static String tender(ProposedAction proposal) {
        return items(proposal.asks());
    }

    static String items(List<ProposedAction.Item> lines) {
        return lines.stream().map(line -> label(line.count(), ActionMenu.words(line.item())))
                .collect(java.util.stream.Collectors.joining(" and "));
    }

    private static boolean namesTender(String input, ProposedAction proposal) {
        int start = input.lastIndexOf(" for ");
        if (start < 0 || proposal.asks().isEmpty() || proposal.asks().size() > 2
                || NEGATIVE.matcher(input.substring(0, start)).find()) { return false; }
        String[] lines = input.substring(start + 5).replaceAll("[.!?]+$", "").split(" (?:and|plus) ", -1);
        if (lines.length != proposal.asks().size()) { return false; }
        java.util.Set<String> matched = new java.util.HashSet<>();
        for (String line : lines) {
            var term = proposal.asks().stream().filter(cost -> {
                String name = ActionMenu.words(cost.item());
                return line.matches("(?:" + StatedPrices.NUMBER + ") (?:"
                        + Pattern.quote(name) + "|" + Pattern.quote(plural(name)) + ")")
                        && amount(line, name).filter(n -> n == cost.count()).isPresent();
            }).findFirst();
            if (term.isEmpty() || !matched.add(term.orElseThrow().item())) { return false; }
        }
        return true;
    }

    private static boolean named(ProposedAction.Item line, String key) {
        return line.item().equalsIgnoreCase(key) || line.item().equalsIgnoreCase(ActionMenu.words(key));
    }

    private static java.util.regex.Matcher countedAmount(String input, String item) {
        return Pattern.compile("\\b(" + StatedPrices.NUMBER + ")\\s+(?:" + Pattern.quote(item) + "|"
                + Pattern.quote(plural(item)) + ")\\b").matcher(input);
    }

    private static Optional<Integer> amount(String input, String item) {
        var found = countedAmount(input, item);
        if (!found.find()) { return Optional.empty(); }
        int value = StatedPrices.number(found.group(1));
        return found.find() ? Optional.empty() : Optional.of(value);
    }

    static String label(int count, String item) {
        return count + " " + (count == 1 ? item : plural(item));
    }

    private static String plural(String item) {
        if (item.endsWith("s") || item.equals("bread") || item.equals("wheat") || item.equals("dirt")) { return item; }
        if (item.endsWith("berry")) { return item.substring(0, item.length() - 1) + "ies"; }
        return item + "s";
    }

    private MerchantSale() {}
}
