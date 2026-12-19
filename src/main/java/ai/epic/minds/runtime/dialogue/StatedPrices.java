package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ActionMenu.PriceFamily;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Holds a reply's spoken prices to the code's: a count of money a resident states for something
 * whose price is fixed this turn is the code's figure, or the sentence is not said (team-lead's
 * order of 2026-11-15, under the maintainer's rule that no model sets, lowers or invents a price; in one
 * paid-talk evaluation run of six the resident said "two emeralds" for a telling the code priced
 * at three).
 *
 * <p>{@link DialogueTurns} calls {@link #checked} on a completed reply before it is shown. The
 * fixed prices are three: what a resident tells for pay of a person ({@link PaidTalk.Offer}, one
 * price), a hire's wage ({@link HireTerms}, so much for so many minutes, in whole multiples up to
 * the longest hire), and a sale from the village's store ({@link Terms}, so much for so many of a
 * thing, in whole lots). A trade from the resident's own goods and an order are bargained over or
 * lowered by what the player brings, so no figure of theirs is wrong by itself and none is checked.
 * Each sentence's counts of a currency in play ("3 emeralds", "two emeralds", "an emerald") are
 * read and checked only against the price the sentence is about, by these rules in this order: a sentence
 * that names a person on offer for pay is about that offer; one that speaks of minutes, a hire, a
 * wage or a work on offer is about the hire; one that names a thing the store sells, and that the
 * resident does not also trade (or which explicitly names the store), is about that sale; and, with exactly one person on offer, a
 * sentence about telling that names no traded thing is about that offer. A sentence about none
 * of them is not checked. A figure the player said in the line being answered is a quotation only
 * for a wage or a sale, and only beside the code's own figure in the same sentence ("not two,
 * three"); a telling's price is never bargained, so there it is mended like any other. A count off its price is mended to the price when
 * there is one figure it can be (the offer's price; the wage for the minutes the sentence names,
 * or the one wage; the store's price for the lots it names, or for one lot), its number written
 * as the reply wrote it, and otherwise the sentence is dropped. Words are mended to the code's
 * figure and lot ("each" cannot turn a store lot into one item), never the code to the words; a reply with nothing left is not said. Pure: no state.
 * Public so that the paid evaluations judge what a player would be shown.
 */
public final class StatedPrices {
    private static final List<String> NUMBER_WORDS = List.of("zero", "one", "two", "three", "four", "five", "six",
            "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
            "seventeen", "eighteen", "nineteen", "twenty");
    static final String NUMBER = "\\d{1,4}|an?|" + String.join("|", NUMBER_WORDS);
    /** A number a player says: in digits or words, not "a", which every line holds. */
    private static final Pattern ANY_NUMBER = Pattern.compile("\\b(\\d{1,4}|" + String.join("|", NUMBER_WORDS) + ")\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SENTENCE = Pattern.compile("[^.!?]+[.!?]*\\s*");
    private static final Pattern MINUTES = Pattern.compile("\\b(" + NUMBER + ")\\s+minutes?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HIRE_WORDS = Pattern.compile("\\b(minutes?|hire|hired|hiring|wages?)\\b",
            Pattern.CASE_INSENSITIVE);
    /** Words of telling: not "know" or "hear", which every "you know" and "let me know" holds. */
    private static final Pattern TELLING = Pattern.compile("\\b(tell|telling|told)\\b",
            Pattern.CASE_INSENSITIVE);

    /** What a check did to one stated price, for the operator line: never a word of the reply. */
    public record Correction(String kind, int stated, int price, boolean dropped) {
    }

    /** The reply as it may be said, empty when nothing is left, and what was mended or dropped. */
    public record Checked(Optional<String> text, List<Correction> corrections) {
    }

    private StatedPrices() {
    }

    /**
     * Checks a reply's spoken prices against this turn's fixed ones.
     *
     * @param reply the resident's words
     * @param heard the line the reply answers, whose numbers may be quoted back
     * @param forPay whom the resident offered to tell of for pay this turn, at the code's price
     * @param menu what the resident could do this turn, with its owner's prices, when it could act
     */
    public static Checked checked(String reply, String heard, List<PaidTalk.Offer> forPay, Optional<ActionMenu> menu) {
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(heard, "heard");
        Objects.requireNonNull(forPay, "forPay");
        Objects.requireNonNull(menu, "menu");
        PriceContext context = context(forPay, menu);
        Optional<HireOffer> hire = context.hire();
        Optional<Prices> store = context.store();
        Set<String> traded = context.traded();
        Set<String> currencies = context.currencies();
        if (currencies.isEmpty()) {
            return new Checked(Optional.of(reply), List.of());
        }
        Pattern money = money(currencies).orElseThrow();
        Set<Integer> quoted = numbers(heard);
        StringBuilder said = new StringBuilder();
        List<Correction> corrections = new ArrayList<>();
        Matcher sentences = SENTENCE.matcher(reply);
        while (sentences.find()) {
            Optional<String> unitChecked = storeUnits(sentences.group(), money, forPay, hire, store, traded, corrections);
            if (unitChecked.isEmpty()) {
                continue;
            }
            String sentence = unitChecked.orElseThrow();
            Set<Integer> stated = new LinkedHashSet<>();
            for (Matcher all = money.matcher(sentence); all.find(); ) {
                stated.add(number(all.group(1)));
            }
            Matcher counts = money.matcher(sentence);
            StringBuilder mended = new StringBuilder();
            boolean drop = false;
            while (counts.find()) {
                int count = number(counts.group(1));
                String currency = counts.group(2).toLowerCase(Locale.ROOT).replaceFirst("s$", "");
                Optional<About> about = about(sentence, currency, forPay, hire, store, traded);
                if (about.isEmpty() || about.orElseThrow().allowed().contains(count)) {
                    continue;
                }
                About priced = about.orElseThrow();
                // A telling's price is never bargained, so the player's own figure is no quotation there; for a
                // wage or a sale it is one only beside the code's own ("not two, three").
                if (!priced.kind().equals("for_pay") && quoted.contains(count)
                        && stated.stream().anyMatch(priced.allowed()::contains)) {
                    continue;
                }
                if (priced.price().isEmpty()) {
                    corrections.add(new Correction(priced.kind(), count, priced.allowed().iterator().next(), true));
                    drop = true;
                    break;
                }
                int price = priced.price().orElseThrow();
                corrections.add(new Correction(priced.kind(), count, price, false));
                counts.appendReplacement(mended, Matcher.quoteReplacement(written(counts.group(1), price) + " "
                        + currency + (price == 1 ? "" : "s")));
            }
            if (!drop) {
                counts.appendTail(mended);
                said.append(quoteSharedSupplies(mended.toString(), money, forPay, hire, store, traded));
            }
        }
        String left = said.toString().strip();
        return new Checked(left.isEmpty() ? Optional.empty() : Optional.of(left), List.copyOf(corrections));
    }

    /** Correct the attributed source in a fixed-price statement, retaining every price and comparison. */
    private static String quoteSharedSupplies(String sentence, Pattern money, List<PaidTalk.Offer> forPay,
                                               Optional<HireOffer> hire, Optional<Prices> store, Set<String> traded) {
        String lower = sentence.toLowerCase(Locale.ROOT);
        Matcher numbers = money.matcher(sentence);
        if (!numbers.find() || !MerchantSale.retailTerms(lower)) { return sentence; }
        String currency = numbers.group(2).toLowerCase(Locale.ROOT).replaceFirst("s$", "");
        if (about(sentence, currency, forPay, hire, store, traded).filter(a -> a.kind().equals("store")).isEmpty()) {
            return sentence;
        }
        // This is a quotation of one of the village's actual prices, never a shop/location lookup.
        return sentence.replaceFirst("(?i)^(\\s*)(?:the|my|our) (?:village )?(?:shop|store)(?: has| sells| offers) ", "$1The village can spare ")
                .replaceFirst("(?i)^(\\s*)(?:the|my|our) (?:village )?(?:shop|store)['’]s ", "$1The village's ")
                .replaceFirst("(?i)\\bfrom (?:the|my|our) (?:village )?(?:shop|store)\\b", "from the village supplies");
    }

    private record PriceContext(Optional<HireOffer> hire, Optional<Prices> store,
                                Set<String> traded, Set<String> currencies) { }

    private static PriceContext context(List<PaidTalk.Offer> forPay, Optional<ActionMenu> menu) {
        Optional<HireOffer> hire = menu.flatMap(found -> found.errands().hire()).filter(offer -> offer.maxMinutes() > 0);
        Optional<Prices> store = menu.flatMap(found -> found.errands().store());
        // Things priced by bargaining (the resident's own trade, an order), whose figures are not checked.
        Set<String> traded = new LinkedHashSet<>();
        menu.flatMap(ActionMenu::trade).ifPresent(prices -> {
            prices.sells().forEach(line -> traded.add(ActionMenu.words(line.itemKey())));
            prices.buys().forEach(line -> traded.add(ActionMenu.words(line.itemKey())));
        });
        menu.flatMap(found -> found.errands().craft()).ifPresent(craft -> craft.makes()
                .forEach(line -> traded.add(ActionMenu.words(line.itemKey()))));
        Set<String> currencies = new LinkedHashSet<>();
        if (!forPay.isEmpty()) {
            currencies.add(ActionMenu.words(PaidTalk.COIN));
        }
        hire.ifPresent(offer -> currencies.add(ActionMenu.words(offer.currencyKey())));
        store.ifPresent(prices -> currencies.add(ActionMenu.words(prices.currencyKey())));
        return new PriceContext(hire, store, traded, currencies);
    }

    private static Optional<Pattern> money(Set<String> currencies) {
        if (currencies.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(Pattern.compile("\\b(" + NUMBER + ")\\s+((?:" + String.join("|", currencies.stream()
                .map(Pattern::quote).toList()) + ")s?)\\b", Pattern.CASE_INSENSITIVE));
    }

    /** Reuses spoken-price recognition; unrelated speech and Minds-only paid talk use no owner price. */
    static Set<PriceFamily> ownerPricesUsed(String reply, List<PaidTalk.Offer> forPay,
                                          Optional<ActionMenu> menu, Optional<ProposedAction> proposal) {
        Set<PriceFamily> used = EnumSet.noneOf(PriceFamily.class);
        proposal.ifPresent(action -> {
            switch (action.action()) {
                case "trade" -> used.add(PriceFamily.TRADE);
                case "sell_from_store", "plant" -> used.add(PriceFamily.STORE);
                case "craft_to_order" -> used.add(PriceFamily.CRAFT);
                case "hire" -> used.add(PriceFamily.HIRE);
                default -> { }
            }
        });
        PriceContext context = context(forPay, menu);
        Set<String> currencies = new LinkedHashSet<>(context.currencies());
        menu.flatMap(ActionMenu::trade).ifPresent(prices -> currencies.add(ActionMenu.words(prices.currencyKey())));
        menu.flatMap(found -> found.errands().craft()).ifPresent(craft -> currencies.add(ActionMenu.words(craft.currencyKey())));
        Optional<Pattern> money = money(currencies);
        if (money.isEmpty()) {
            return Set.copyOf(used);
        }
        Matcher sentences = SENTENCE.matcher(reply);
        while (sentences.find()) {
            String sentence = sentences.group();
            String lower = sentence.toLowerCase(Locale.ROOT);
            Matcher counts = money.orElseThrow().matcher(sentence);
            while (counts.find()) {
                String currency = counts.group(2).toLowerCase(Locale.ROOT).replaceFirst("s$", "");
                Optional<About> subject = about(sentence, currency, forPay, context.hire(), context.store(), context.traded());
                if (subject.isPresent()) {
                    switch (subject.orElseThrow().kind()) {
                        case "store" -> used.add(PriceFamily.STORE);
                        case "hire" -> used.add(PriceFamily.HIRE);
                        default -> { } // for_pay belongs to Minds, not Villagers' price authority.
                    }
                } else {
                    menu.flatMap(ActionMenu::trade).filter(prices -> currency.equals(ActionMenu.words(prices.currencyKey())))
                            .filter(prices -> java.util.stream.Stream.concat(prices.sells().stream(), prices.buys().stream())
                                    .anyMatch(line -> lower.contains(ActionMenu.words(line.itemKey()))))
                            .ifPresent(ignored -> used.add(PriceFamily.TRADE));
                    menu.flatMap(found -> found.errands().craft()).filter(craft -> currency.equals(ActionMenu.words(craft.currencyKey())))
                            .filter(craft -> craft.makes().stream().anyMatch(line -> lower.contains(ActionMenu.words(line.itemKey()))))
                            .ifPresent(ignored -> used.add(PriceFamily.CRAFT));
                }
            }
        }
        return Set.copyOf(used);
    }

    /**
     * A spoken bid spends the resident's currency. A native trade can quote it, but a plain
     * dialogue line cannot promise it or create credit against money the resident expects later.
     * Only the resident's own currency is read here.
     */
    static Optional<String> unbackedBid(String reply, Optional<ActionMenu> menu) {
        var prices = menu.flatMap(ActionMenu::trade);
        String currency = ActionMenu.words(prices.map(Prices::currencyKey).orElse(PaidTalk.COIN));
        String words = reply.toLowerCase(Locale.ROOT).replace('’', '\'');
        String pay = "\\bi(?:'ll| will| can| would|'d) (?:give|offer|pay)(?: you)? ";
        var amount = Pattern.compile(pay + "(" + NUMBER + ") " + Pattern.quote(currency) + "s?\\b").matcher(words);
        boolean deferred = Pattern.compile("\\bi(?:'ll| will) (?:have (?:the )?(?:coin|money|payment) "
                + "(?:by|at|then|later)|pay you (?:there|then|tomorrow|later|at the))\\b").matcher(words).find();
        if (!deferred && !amount.find()) { return Optional.empty(); }
        if (prices.isPresent() && prices.orElseThrow().currencyCarried() == 0) {
            return Optional.of("I have no " + currency + "s" + " to pay with right now.");
        }
        return Optional.of("We'd have to settle an exact trade first.");
    }

    /** The fixed price a sentence is about: its kind, every figure it may be, and the one to mend to, if one. */
    private record About(String kind, Set<Integer> allowed, Optional<Integer> price) {
    }

    private static Optional<About> about(String sentence, String currency, List<PaidTalk.Offer> forPay,
                                         Optional<HireOffer> hire, Optional<Prices> store, Set<String> traded) {
        String lower = sentence.toLowerCase(Locale.ROOT);
        boolean coin = currency.equals(ActionMenu.words(PaidTalk.COIN));
        for (PaidTalk.Offer offer : forPay) {
            if (coin && Pattern.compile("\\b" + Pattern.quote(offer.name().toLowerCase(Locale.ROOT)) + "\\b")
                    .matcher(lower).find()) {
                return Optional.of(new About("for_pay", Set.of(offer.emeralds()), Optional.of(offer.emeralds())));
            }
        }
        if (hire.isPresent() && currency.equals(ActionMenu.words(hire.orElseThrow().currencyKey()))
                && (HIRE_WORDS.matcher(lower).find() || hire.orElseThrow().works().stream()
                .anyMatch(terms -> Pattern.compile("\\b" + Pattern.quote(terms.work()) + "\\b").matcher(lower).find()))) {
            return Optional.of(wage(lower, hire.orElseThrow()));
        }
        for (Terms line : storeTerms(lower, currency, store, traded)) {
            return Optional.of(sale(lower, ActionMenu.words(line.itemKey()), line));
        }
        boolean namesAThing = traded.stream().anyMatch(lower::contains) || store.stream()
                .flatMap(prices -> prices.sells().stream()).anyMatch(line -> lower.contains(ActionMenu.words(line.itemKey())));
        if (coin && forPay.size() == 1 && TELLING.matcher(lower).find() && !namesAThing) {
            int price = forPay.getFirst().emeralds();
            return Optional.of(new About("for_pay", Set.of(price), Optional.of(price)));
        }
        return Optional.empty();
    }

    /** Explicit store wording resolves the overlap with a resident's own bargained goods. */
    private static List<Terms> storeTerms(String lower, String currency, Optional<Prices> store,
                                          Set<String> traded) {
        if (store.isEmpty() || !currency.equals(ActionMenu.words(store.orElseThrow().currencyKey()))) {
            return List.of();
        }
        boolean namedStore = MerchantSale.namesSharedSource(lower);
        return store.orElseThrow().sells().stream().filter(line -> {
            String thing = ActionMenu.words(line.itemKey());
            boolean own = Pattern.compile("\\bmy\\s+(?:own\\s+)?" + Pattern.quote(thing) + "\\b")
                    .matcher(lower).find();
            return lower.contains(thing) && (!traded.contains(thing) || namedStore && !own);
        }).toList();
    }

    /** A per-item phrase cannot turn a fixed store lot into a model-priced single item. */
    private static Optional<String> storeUnits(String sentence, Pattern money, List<PaidTalk.Offer> forPay,
                                                Optional<HireOffer> hire, Optional<Prices> store,
                                                Set<String> traded, List<Correction> corrections) {
        Matcher units = Pattern.compile(money.pattern() + "\\s+(?:each|apiece)\\b", Pattern.CASE_INSENSITIVE)
                .matcher(sentence);
        String lower = sentence.toLowerCase(Locale.ROOT);
        StringBuilder mended = new StringBuilder();
        while (units.find()) {
            String currency = units.group(2).toLowerCase(Locale.ROOT).replaceFirst("s$", "");
            Optional<About> subject = about(sentence, currency, forPay, hire, store, traded);
            if (subject.isEmpty() || !subject.orElseThrow().kind().equals("store")) {
                continue;
            }
            List<Terms> matching = storeTerms(lower, currency, store, traded);
            if (matching.isEmpty()) {
                continue;
            }
            int stated = number(units.group(1));
            if (matching.size() != 1) {
                corrections.add(new Correction("store_unit", stated, 0, true));
                return Optional.empty();
            }
            Terms term = matching.getFirst();
            if (term.items() == 1) {
                continue;
            }
            corrections.add(new Correction("store_unit", stated, term.currency(), false));
            units.appendReplacement(mended, Matcher.quoteReplacement(written(units.group(1), term.currency())
                    + " " + currency + (term.currency() == 1 ? "" : "s") + " per " + term.items() + " "
                    + ActionMenu.words(term.itemKey())));
        }
        units.appendTail(mended);
        return Optional.of(mended.toString());
    }

    /** A hire's wage: whole multiples of each work's terms up to the longest hire, mended by the minutes named. */
    private static About wage(String lower, HireOffer offer) {
        Set<Integer> allowed = new LinkedHashSet<>();
        for (HireTerms terms : offer.works()) {
            for (int times = 1; times * terms.minutes() <= offer.maxMinutes(); times++) {
                allowed.add(times * terms.currency());
            }
        }
        List<HireTerms> works = offer.works().stream().filter(terms -> Pattern.compile("\\b" + Pattern.quote(terms.work())
                + "\\b").matcher(lower).find()).toList();
        List<HireTerms> candidates = works.isEmpty() ? offer.works() : works;
        Matcher minutes = MINUTES.matcher(lower);
        Optional<Integer> price = Optional.empty();
        if (candidates.size() == 1) {
            HireTerms terms = candidates.getFirst();
            boolean said = minutes.find();
            int named = said ? number(minutes.group(1)) : terms.minutes();
            price = named % terms.minutes() == 0 && named <= offer.maxMinutes()
                    ? Optional.of(named / terms.minutes() * terms.currency()) : Optional.empty();
            if (said && price.isPresent()) {
                return new About("hire", Set.of(price.orElseThrow()), price); // So many minutes are one wage.
            }
        }
        return new About("hire", allowed.isEmpty() ? Set.of(0) : allowed, price);
    }

    /** A sale from the store: whole lots of the thing named, mended by the count of the thing the sentence names. */
    private static About sale(String lower, String thing, Terms line) {
        Set<Integer> allowed = new LinkedHashSet<>();
        int lots = Math.max(1, line.available() / line.items());
        for (int times = 1; times <= lots; times++) {
            allowed.add(times * line.currency());
        }
        Matcher counted = Pattern.compile("\\b(" + NUMBER + ")\\s+" + Pattern.quote(thing)).matcher(lower);
        boolean named = counted.find();
        int items = named ? number(counted.group(1)) : line.items();
        Optional<Integer> price = items % line.items() == 0 ? Optional.of(items / line.items() * line.currency())
                : Optional.empty();
        // So many of the thing are one price, as so many minutes are one wage.
        return new About("store", named && price.isPresent() ? Set.of(price.orElseThrow()) : allowed, price);
    }

    private static Set<Integer> numbers(String line) {
        Set<Integer> found = new LinkedHashSet<>();
        Matcher matcher = ANY_NUMBER.matcher(line);
        while (matcher.find()) {
            found.add(number(matcher.group(1)));
        }
        return found;
    }

    static int number(String word) {
        String lower = word.toLowerCase(Locale.ROOT);
        if (lower.equals("a") || lower.equals("an")) {
            return 1;
        }
        int index = NUMBER_WORDS.indexOf(lower);
        return index >= 0 ? index : Integer.parseInt(lower);
    }

    /** The code's figure written as the reply wrote its own: in digits, or in words up to twenty. */
    static String written(String as, int price) {
        boolean digits = Character.isDigit(as.charAt(0));
        String text = digits || price >= NUMBER_WORDS.size() ? Integer.toString(price) : NUMBER_WORDS.get(price);
        return Character.isUpperCase(as.charAt(0)) && !digits
                ? Character.toUpperCase(text.charAt(0)) + text.substring(1) : text;
    }
}
