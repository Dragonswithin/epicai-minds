package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Interprets a direct invitation to request some food without treating it as a quantity,
 * payment or completed handover. The resident can name a quantity through
 * {@link ConversationApprovals}. A condition about having no coin uses the resident's
 * own captured and current purse. A scarce purse is disclosed to the donor. This value belongs to one explicitly opened dialogue turn.
 */
record FoodGiftInvitation(String itemKey, String condition) {
    private static final Pattern DIRECT = Pattern.compile(
            "(?:i (?:can|could|want to|would like to) give you|you can have) some "
            + "([a-z]+(?: [a-z]+){0,3}?)(?: (as a gift|for free|if you(?: are|'re) "
            + "(?:hard up on coin|out of coin|short on coin)))?[.!?]?");

    private static final Pattern RETURN_GOODS = Pattern.compile(
            "\\b(?:it|them|those|that) for (?:my|your|some|a|an|one|two|three|[0-9]+)\\b"
            + "|\\b(?:i(?:'ll| will|'d| would) give you|you can have my)\\b");

    static Optional<FoodGiftInvitation> from(String input, Predicate<String> isFood) {
        var match = DIRECT.matcher(input.strip().toLowerCase(Locale.ROOT).replace('’', '\''));
        if (!match.matches()) { return Optional.empty(); }
        String key = "minecraft:" + match.group(1).replace(' ', '_');
        return isFood.test(key) ? Optional.of(new FoodGiftInvitation(key,
                Optional.ofNullable(match.group(2)).orElse(""))) : Optional.empty();
    }

    boolean available(Optional<ActionMenu> menu) {
        if (menu.filter(ActionMenu::takes).isEmpty()) { return false; }
        if (!condition.startsWith("if ")) { return true; }
        return menu.flatMap(ActionMenu::trade)
                .filter(prices -> !condition.endsWith("out of coin") || prices.currencyCarried() == 0).isPresent();
    }

    /** A one-sided TRADE sometimes encodes a food request. A genuine barter keeps both sides. */
    boolean oneSidedRequest(ProposedAction action) {
        return (action.action().equals("trade") || action.action().equals("take"))
                && action.place().isEmpty() && action.target().isEmpty() && action.gives().isEmpty();
    }

    GiftRequestWords.Reply request(Optional<ProposedAction> model, String words, Optional<ActionMenu> captured,
                                   Optional<ActionMenu> current, GiftRequestWords.Reply checkedSpeech) {
        if (model.isEmpty() && !available(captured)) { return checkedSpeech; }
        if (!available(captured) || !available(current)) {
            return new GiftRequestWords.Reply("Could we clarify the gift first?", Optional.empty(), "gift_condition_unconfirmed");
        }
        int count;
        if (model.isPresent()) {
            var lines = ActionMenu.asked(model.orElseThrow().asks()).orElse(List.of());
            if (lines.size() != 1 || !lines.getFirst().itemKey().equals(itemKey)) {
                return new GiftRequestWords.Reply("What would you like to offer?", Optional.empty(), "gift_item_unconfirmed");
            }
            count = lines.getFirst().count();
        } else {
            // A spoken quantity belongs to the resident's request. The donor has named no quantity.
            var open = new FreeFoodShare.Offer(ActionMenu.words(itemKey), itemKey, ProposedAction.MAX_COUNT, null);
            var spoken = FreeFoodShare.proposed(open, words);
            if (spoken.isPresent()) {
                count = spoken.orElseThrow().asks().getFirst().count();
            } else {
                var single = new FreeFoodShare.Offer(ActionMenu.words(itemKey), itemKey, 1, 1);
                if (single.assentToExactShare(words).isEmpty()) { return checkedSpeech; }
                count = 1;
            }
        }
        var terms = new FreeFoodShare.Offer(ActionMenu.words(itemKey), itemKey, count, count);
        String objection = terms.opposingTerms(words);
        if (objection.isEmpty() && RETURN_GOODS.matcher(words.toLowerCase(Locale.ROOT).replace('’', '\'')).find()) {
            objection = "counterpayment";
        }
        // The exact TAKE already states willingness. General uncertainty words used for
        // reconstructing an absent action cannot veto it ("No coin on me. One loaf will do.").
        if (!objection.isEmpty()) {
            return new GiftRequestWords.Reply(objection.equals("resident_declined")
                    ? "Thank you for offering, but I'll pass." : "Could we clarify the terms first?",
                    Optional.empty(), objection);
        }
        String purse = "";
        if (condition.startsWith("if ")) {
            var prices = current.flatMap(ActionMenu::trade).orElseThrow();
            if (prices.currencyCarried() > 0) {
                purse = "I have " + MerchantSale.label(prices.currencyCarried(), ActionMenu.words(prices.currencyKey())) + ". ";
            }
        }
        var ask = new ResidentActionPort.Stack(itemKey, count);
        var take = new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item(itemKey, count)));
        return new GiftRequestWords.Reply(purse + "Could I have " + GiftRequestWords.items(List.of(ask)) + " as a gift?",
                Optional.of(take), "food_gift_request");
    }
}
