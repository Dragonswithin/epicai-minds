package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Projects the player's explicit ownership wording onto the two sides of a barter inquiry.
 * A named item describes a request, not verified stock or an agreed quantity. The resident
 * may decline or propose quantities. {@link MerchantSale} and Villagers still judge the
 * original bill before publication or opening. This value belongs to one dialogue turn.
 */
record BarterDirection(String residentItem, int residentCount, String playerItem, int playerCount, Question question, int pendingQuantity) {
    enum Question { NONE, DIRECTION, QUANTITY }

    private static final Pattern QUANTITY = Pattern.compile(
            "(?:how about|make (?:it|that)|what about) (" + StatedPrices.NUMBER + ")(?: (.+?))?[?!.]?");
    private static final Pattern COUNT = Pattern.compile("^(?:my |your )?(" + StatedPrices.NUMBER + ") ");
    private static final Pattern REVERSE = Pattern.compile(
            "(?:actually,? )?(?:i meant (?:it )?|i mean )?(?:the other way (?:around|round)|the reverse)[.?!]?");

    /** Retains only a published negotiation and the recipients who heard both sides. */
    record Discussion(BarterDirection inquiry, Set<UUID> audience, Optional<String> askedAmountOf) {
        Discussion {
            audience = Set.copyOf(audience);
        }

        Optional<BarterDirection> continueFor(List<UUID> listeners, String input, Predicate<String> isItem) {
            if (!audience.containsAll(listeners)) { return Optional.empty(); }
            String line = normalize(input);
            var amount = SHORT_ANSWER.matcher(line);
            if (askedAmountOf.isPresent() && amount.matches()) {
                return inquiry.followUp("how about " + amount.group(1) + " " + ActionMenu.words(askedAmountOf.get()), isItem);
            }
            return inquiry.followUp(line, isItem);
        }
    }

    private static final Pattern SHORT_ANSWER = Pattern.compile("(" + StatedPrices.NUMBER + ")[.!]?");
    private static final Pattern ASKS_AMOUNT = Pattern.compile("how (?:many|much) (.+?) "
            + "(?:(?:did|do) you have in mind|were you thinking of|were you thinking|are you offering"
            + "|can you spare|do you want|are you looking for)\\?");

    Discussion published(String words, Set<UUID> audience) {
        return new Discussion(this, audience, missingAmount(normalize(words)));
    }

    private Optional<String> missingAmount(String words) {
        var questionWords = ASKS_AMOUNT.matcher(words);
        if (question != Question.NONE || !questionWords.matches()) { return Optional.empty(); }
        String item = questionWords.group(1);
        boolean fromVisitor = words.endsWith("are you offering?") || words.endsWith("can you spare?");
        boolean fromResident = words.endsWith("do you want?") || words.endsWith("are you looking for?");
        if (playerCount == 0 && !fromResident && item.matches(noun(playerItem))) { return Optional.of(playerItem); }
        if (residentCount == 0 && !fromVisitor && item.matches(noun(residentItem))) { return Optional.of(residentItem); }
        return Optional.empty();
    }

    Optional<BarterDirection> followUp(String input, Predicate<String> isItem) {
        String line = normalize(input);
        if (question != Question.NONE) {
            String answer = line.replaceFirst("^(?:i(?: am|'m) offering |i meant |the )", "").replaceFirst("[.?!]$", "");
            var named = goods(answer, isItem);
            if (named.filter(playerItem::equals).isPresent()) {
                return Optional.of(new BarterDirection(residentItem, residentCount, playerItem,
                        question == Question.QUANTITY ? pendingQuantity : playerCount, Question.NONE, 0));
            }
            if (named.filter(residentItem::equals).isPresent()) {
                return Optional.of(question == Question.DIRECTION
                        ? new BarterDirection(playerItem, playerCount, residentItem, residentCount, Question.NONE, 0)
                        : new BarterDirection(residentItem, pendingQuantity, playerItem, playerCount, Question.NONE, 0));
            }
        }
        if (question != Question.DIRECTION && REVERSE.matcher(line).matches()) {
            return Optional.of(new BarterDirection(playerItem, playerCount, residentItem, residentCount, Question.NONE, 0));
        }
        var quantity = QUANTITY.matcher(line);
        if (question == Question.DIRECTION || !quantity.matches()) { return Optional.empty(); }
        int count = StatedPrices.number(quantity.group(1));
        if (count <= 0 || count > ProposedAction.MAX_COUNT) { return Optional.empty(); }
        Optional<String> named = Optional.ofNullable(quantity.group(2)).flatMap(words -> goods(words, isItem));
        if (quantity.group(2) != null && named.isEmpty()) { return Optional.empty(); }
        boolean theirs = named.map(playerItem::equals).orElse(playerCount > 0 && residentCount == 0);
        boolean ours = named.map(residentItem::equals).orElse(residentCount > 0 && playerCount == 0);
        if (!theirs && !ours && named.isPresent()) { return Optional.empty(); }
        return Optional.of(new BarterDirection(residentItem, ours ? count : residentCount,
                playerItem, theirs ? count : playerCount, ours || theirs ? Question.NONE : Question.QUANTITY, ours || theirs ? 0 : count));
    }

    private static int count(String words) {
        var counted = COUNT.matcher(words);
        return counted.find() ? StatedPrices.number(counted.group(1)) : 0;
    }

    private static final Pattern INQUIRY = Pattern.compile(
            "(?:(?:i(?:'d| would) (?:like|love) to|i (?:want to|can)|can (?:we|i)|could we|would you|let's) )?"
            + "(?:trade|swap|exchange|barter) ([a-z0-9 ']{1,72}?) for ([a-z0-9 ']{1,72}?)"
            + "(?:,? if (?:that works for you|you like|you want))?[?!.]?");
    private static final Pattern PLAYER_PAYS = Pattern.compile(
            "(?:i(?:'ll| will| can| could) (?:give|offer) you|would you take|will you take) (.+?) for (.+?)[?!.]?");
    private static final Pattern PLAYER_BUYS = Pattern.compile(
            "(?:(?:can|could) i buy|(?:would|will|can|could) you (?:trade|swap|sell) me) (.+?) (?:with|for) (.+?)[?!.]?");
    private static final Pattern REFUSES = Pattern.compile(
            "\\bi(?:'d| would) rather keep\\b|\\bi (?:won't|can't|cannot|will not|don't want to) (?:spare|part with|trade|sell)\\b");

    static Optional<BarterDirection> from(String input, Predicate<String> isItem) {
        String line = normalize(input);
        var pays = PLAYER_PAYS.matcher(line);
        if (pays.matches()) { return directed(pays.group(2), pays.group(1), isItem); }
        var buys = PLAYER_BUYS.matcher(line);
        if (buys.matches()) { return directed(buys.group(1), buys.group(2), isItem); }
        var match = INQUIRY.matcher(line);
        if (!match.matches()) { return Optional.empty(); }
        String left = match.group(1), right = match.group(2);
        boolean leftOwned = playerOwns(left) || right.startsWith("your ");
        boolean rightOwned = playerOwns(right) || left.startsWith("your ");
        if (!leftOwned && !rightOwned) {
            return terms(left, right, isItem, Question.DIRECTION);
        }
        if (leftOwned && rightOwned) { return Optional.empty(); }
        return directed(leftOwned ? right : left, leftOwned ? left : right, isItem);
    }

    private static Optional<BarterDirection> directed(String residentWords, String playerWords, Predicate<String> isItem) {
        if (playerOwns(residentWords) || playerWords.startsWith("your ")) { return Optional.empty(); }
        return terms(residentWords, playerWords, isItem, Question.NONE);
    }

    private static Optional<BarterDirection> terms(String residentWords, String playerWords,
                                                  Predicate<String> isItem, Question question) {
        var resident = goods(residentWords, isItem);
        var player = goods(playerWords, isItem);
        return resident.flatMap(gives -> player.filter(asks -> !asks.equals(gives))
                .map(asks -> new BarterDirection(gives, count(residentWords), asks, count(playerWords), question, 0)));
    }

    private static boolean playerOwns(String words) {
        return words.startsWith("my ") || words.endsWith(" i have") || words.endsWith(" i've got")
                || words.endsWith(" i'm carrying");
    }

    private static Optional<String> goods(String words, Predicate<String> isItem) {
        String name = words.replaceFirst("^(?:my|your) ", "").replaceFirst("^(?:some|" + StatedPrices.NUMBER + ") ", "")
                .replaceFirst(" (?:i have|i've got|i'm carrying)$", "");
        return SpokenTradeStock.item(name, isItem);
    }

    private static String normalize(String line) {
        return line.strip().toLowerCase(Locale.ROOT).replace('’', '\'');
    }

    /** Keeps a refusal or an existing matching structured proposal. Unconfirmed terms lead back to the trade gesture. */
    GiftRequestWords.Reply checked(String reply, Optional<ProposedAction> action) {
        if (question != Question.NONE) {
            return new GiftRequestWords.Reply(clarifyingQuestion(), Optional.empty());
        }
        String words = normalize(reply);
        String ours = noun(residentItem), theirs = noun(playerItem);
        boolean backwards = Pattern.compile("\\b(?:your " + ours + "|my " + theirs + ")\\b"
                + "|\\b" + ours + " (?:won't|will not|can't|cannot|will|can) (?:get|buy) you (?:any |some )?"
                + theirs + "\\b|\\b" + theirs + " from me\\b").matcher(words).find();
        if (action.isEmpty() && backwards) { return clarify(); }
        if (missingAmount(words).isPresent()) { return new GiftRequestWords.Reply(reply, Optional.empty()); }
        if (REFUSES.matcher(words).find()) { return new GiftRequestWords.Reply(MerchantSale.refusal(reply), Optional.empty()); }
        if (action.isPresent()) {
            var offer = action.orElseThrow();
            if (!(offer.action().equals("trade") || offer.action().equals("sell_from_store")) || !offer.place().isEmpty() || !offer.target().isEmpty()
                    || !matches(offer.gives(), residentItem) || !matches(offer.asks(), playerItem)) { return clarify(); }
            return new GiftRequestWords.Reply(reply, action);
        }
        return clarify();
    }

    /** Called after the owner accepts the final bill. A change to an explicit quantity is a counteroffer. */
    MerchantSale.Offer judged(MerchantSale.Offer sale) {
        if (sale.action().isEmpty()) { return sale; }
        var bill = sale.action().orElseThrow();
        var gives = bill.gives().getFirst();
        var asks = bill.asks().getFirst();
        boolean counter = residentCount > 0 && residentCount != gives.count()
                || playerCount > 0 && playerCount != asks.count();
        String terms = MerchantSale.label(gives.count(), ActionMenu.words(residentItem)) + " for "
                + MerchantSale.label(asks.count(), ActionMenu.words(playerItem));
        if (counter) {
            return new MerchantSale.Offer("I'd trade " + terms + " instead.", Optional.empty(), sale.judge(), true);
        }
        return sale;
    }

    String clarifyingQuestion() {
        return question == Question.DIRECTION
                ? "Which are you offering me, " + ActionMenu.words(playerItem) + " or " + ActionMenu.words(residentItem) + "?"
                : "Which amount did you want to change, the " + ActionMenu.words(playerItem)
                        + " or the " + ActionMenu.words(residentItem) + "?";
    }

    private GiftRequestWords.Reply clarify() {
        return new GiftRequestWords.Reply("You’re offering " + ActionMenu.words(playerItem) + " for "
                + ActionMenu.words(residentItem) + ". Face me and use Swap Hands to see the trade terms.", Optional.empty());
    }

    private static boolean matches(List<ProposedAction.Item> lines, String key) {
        return lines.size() == 1 && (lines.getFirst().item().equalsIgnoreCase(key)
                || lines.getFirst().item().equalsIgnoreCase(ActionMenu.words(key)));
    }

    private static String noun(String key) {
        String name = ActionMenu.words(key);
        String plural = MerchantSale.label(2, name).substring(2);
        return "(?:" + Pattern.quote(name) + "|" + Pattern.quote(plural) + ")";
    }
}
