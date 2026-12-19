package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Keeps a spoken request for a player's gift on the same turn as its structured TAKE. Reads speech
 * against the same conversation's delivered items and the original ground or inventory handover
 * to answer receipt questions. A resident's published refusal and the player's original declined
 * approval identify whose decision ended an offer. The proposal and
 * owner's menu supply item keys and counts to {@link ConversationActions}. This class cannot
 * issue, approve or settle an exchange. Handover instructions come from the displayed, still-open offer.
 */
public final class GiftRequestWords {
    private static final Pattern OFFERING = Pattern.compile(
            "\\b(?:you can have|to share|as a gift|i (?:can|could|want to|would like to) give you|i (?:brought|offer) you|"
                    + "here(?: you go| they are|'s| are)|there you (?:go|are)|(?:first )?take (?:this|that|the|these|those|my)|did you (?:get|receive) (?:it|them|the|my))\\b");
    private static final Pattern ASKS = Pattern.compile(
            "\\b(?:i(?:'ll| will|'d| would) (?:gladly )?(?:take|accept|keep)|give me|(?:could|may) i have)\\b");
    // These are directions to transfer possession even if the player's earlier wording was unfamiliar.
    private static final Pattern HANDOVER = Pattern.compile(
            "\\b(?:hand (?:it|them|those|the .{1,40}?) over|(?:give|pass|toss|throw|hand) (?:them|it|those) (?:here|over|to me)|hand me)\\b");
    private static final Pattern SHARE = Pattern.compile("\\b(?:" + StatedPrices.NUMBER
            + ")\\s+[a-z ][a-z ]{0,40}\\b(?:would be (?:enough|plenty|lovely)|will do)\\b");
    private static final Pattern DELIVERED_QUESTION = Pattern.compile("\\bdid you (?:get|receive)\\b");
    private static final Pattern PICKUP_QUESTION = Pattern.compile(
            "^did you pick up (.+?) (?:that |which )?i (?:just )?(?:tossed|dropped|threw)(?: (?:to you|on the ground|at your feet))?[.!?]*$");
    private static final Pattern DIRECT_HANDOVER = Pattern.compile("^(?:first[, ]+)?(?:please )?take (.+)$");
    private static final Pattern HANDOVER_FOLLOWUP = Pattern.compile("^(?:here|there) (?:you go|you are|they are|it is)\\b[,.!?\\s]*");
    private static final Pattern RECEIVED = Pattern.compile(
            "\\b(?:thank(?:s| you)(?: kindly| so much)?(?:, [a-z_]+,)? for (?:the|your|those|these) (?!(?:(?:kind|generous|bread|food) )?(?:offer|kindness|help|advice|time|thought)\\b)|i(?:'ve| have)? (?:already )?(?:received|got|took) |"
                    + "you(?:'ve| have)? (?:given|handed|gave) me |(?:they|it)(?:'re|'s| are| is) (?:mine|in my hands))");
    private static final Pattern COUNT = Pattern.compile("\\b(" + StatedPrices.NUMBER + ")\\s+");
    private static final String CLARIFY = "That's kind of you. Shall we settle on what I'd take first?";
    /** A visitor's line that asks for an exchange: trading words, or goods for a counted emerald or diamond price. */
    private static final Pattern TRADE_REQUEST = Pattern.compile(
            "\\b(?:trade|buy|sell|swap|in exchange|for (?:an?|\\d{1,4}|one|two|three|four|five|six|seven|eight|nine|ten) (?:emeralds?|diamonds?))\\b");
    /** A visitor asking what is on offer or at what price, which names no bill of its own. */
    private static final Pattern TERMS_QUESTION = Pattern.compile("^(?:and |so |well,? )?(?:what|which|how much|how many)\\b.*\\?");
    /** Said when the resident asks for a hand-over that no trade backs and the visitor asked to trade. */
    private static final String NO_TRADE = "I can't make that trade just now.";

    /** Owner-confirmed handover retained for one conversation; only a ground receipt confirms a pickup. */
    record Delivery(ResidentActionPort.Ask ask, boolean pickedUp) {
        List<Stack> items() { return ask.playerGives(); }
    }

    /** Checked spoken line and the original proposal, if it is still safe to put to the owner. */
    record Reply(String words, Optional<ProposedAction> action, String reason) {
        Reply(String words, Optional<ProposedAction> action) { this(words, action, "speech"); }
    }

    static boolean namedGift(ProposedAction action, List<PaidTalk.Offer> forPay) {
        return action.action().equals("take") && action.target().isEmpty()
                && ConversationActions.unnamedSale(action, forPay).isEmpty();
    }

    static Reply checked(String input, String reply, Optional<ProposedAction> proposed, boolean gift,
                         Optional<ActionMenu> captured, Optional<ActionMenu> current, boolean awaitingGift,
                         Supplier<Optional<AgreementButtons.Offer>> actionableGift,
                         Optional<Delivery> delivery, Optional<Stack> declinedGift,
                         Optional<ResidentActionPort.ApprovalOffer> playerDeclined,
                         Optional<FreeFoodShare.Offer> offered, Predicate<String> knownItem) {
        var keep = new Reply(reply, proposed);
        String said = normalized(reply);
        String heard = normalized(input);
        List<Stack> delivered = delivery.map(Delivery::items).orElseGet(List::of);
        var pickup = PICKUP_QUESTION.matcher(heard.strip());
        var question = DELIVERED_QUESTION.matcher(heard.strip());
        boolean asksPickup = pickup.matches();
        boolean asksReceipt = question.lookingAt();
        if (playerDeclined.isPresent() && (asksPickup || asksReceipt)) {
            String item = asksPickup ? pickup.group(1) : heard.strip().substring(question.end());
            List<Stack> declined = playerDeclined.orElseThrow().ask().playerGives();
            if (sameGiftReference(item, declined)) {
                return new Reply("We called off that gift of " + items(declined) + ".", Optional.empty(), "player_declined_gift");
            }
        }
        if (asksPickup) {
            String item = pickup.group(1);
            if (delivery.isPresent() && sameGiftReference(item, delivered)) {
                String words = delivery.orElseThrow().pickedUp() ? "I picked up " + items(delivered) + "."
                        : "I received " + items(delivered) + " from your inventory.";
                return new Reply(words, Optional.empty(), "settled_gift");
            }
            if ((awaitingGift || delivery.isPresent()) && namesGoods(item, knownItem)) {
                return new Reply("I can't confirm picking that up.", Optional.empty(), "unconfirmed_gift");
            }
            if (declinedGift.isPresent()) {
                var declined = List.of(declinedGift.orElseThrow());
                if (sameGiftReference(item, declined)) {
                    return new Reply("I passed on your offer of " + items(declined) + ".", Optional.empty(), "declined_gift");
                }
            }
        }
        var direct = DIRECT_HANDOVER.matcher(heard.strip());
        if (awaitingGift && (proposed.isEmpty() || gift) && direct.matches()) {
            var original = actionableGift.get();
            if (original.isPresent() && !sameGiftReference(direct.group(1), original.orElseThrow().ask().playerGives())) {
                return new Reply("My offer was for " + items(original.orElseThrow().ask().playerGives()) + ".", Optional.empty(), "original_pending");
            }
            return handoverInstructions(original, false);
        }
        if (handoverFollowup(input, delivered)) {
            if (awaitingGift) { return handoverInstructions(actionableGift.get(), false); }
            if (!delivered.isEmpty()) { return new Reply("That'll come in handy.", Optional.empty(), "settled_gift"); }
        }
        if (asksReceipt) {
            String reference = heard.strip().substring(question.end());
            if (!delivered.isEmpty() && sameGiftReference(reference, delivered)) {
                return new Reply("I received " + items(delivered) + ". Thank you.", Optional.empty(), "settled_gift");
            }
            if ((awaitingGift || !delivered.isEmpty()) && (proposed.isEmpty() || gift)
                    && namesGoods(reference, knownItem)) {
                return new Reply("I can't confirm that handover.", Optional.empty(), "unconfirmed_gift");
            }
        }
        if (!gift) {
            if (proposed.isPresent()) {
                if (proposed.orElseThrow().action().equals(ProposedAction.OPEN_GIFT) && RECEIVED.matcher(said).find()) {
                    return new Reply("What would you like to give me?", proposed);
                }
                return keep; // Native sales and paid information have their own terms.
            }
            boolean received = RECEIVED.matcher(said).find();
            boolean demand = HANDOVER.matcher(said).find();
            if (!demand && ((!OFFERING.matcher(heard).find() && offered.isEmpty() && !awaitingGift)
                    || (!received && !ASKS.matcher(said).find() && !SHARE.matcher(said).find()))) {
                return keep;
            }
            if (awaitingGift) { return handoverInstructions(actionableGift.get(), received); }
            // A visitor who offered nothing and asked for a trade is not thanked for a kindness.
            boolean offering = OFFERING.matcher(heard).find() || offered.isPresent();
            // Asked what it would trade, a resident naming its terms ("I'd take one emerald for ...") is answering,
            // not asking for a hand-over; on the test server (2026-11-22) that answer was replaced by the refusal below.
            // Its figures are still checked as stated prices. A demand to hand something over is not kept.
            if (!offering && !demand && !received && TERMS_QUESTION.matcher(heard.strip()).find()) { return keep; }
            boolean trade = !offering && TRADE_REQUEST.matcher(heard).find();
            return new Reply(trade ? NO_TRADE : CLARIFY, Optional.empty(), trade ? "unbacked_trade_request" : "unbacked_handover");
        }

        ProposedAction action = proposed.orElseThrow();
        if (awaitingGift) { return handoverInstructions(actionableGift.get(), false); }
        if (!action.gives().isEmpty() || !action.place().isEmpty()) { return withheld("extra_terms"); }
        if (captured.filter(ActionMenu::takes).isEmpty()) { return withheld("captured_take_unavailable"); }
        if (current.filter(ActionMenu::takes).isEmpty()) { return withheld("current_take_unavailable"); }
        if (!(current.orElseThrow().resolve(action) instanceof ActionMenu.Resolution.Request request)) {
            return withheld("owner_terms_unresolved");
        }
        List<Stack> asks = request.playerGives();
        var exact = offered.filter(terms -> terms.share() != null);
        if (exact.isPresent()) {
            var terms = exact.orElseThrow();
            if (!request.residentGives().isEmpty() || !asks.equals(List.of(new Stack(terms.key(), terms.share())))) {
                return withheld("share_mismatch");
            }
            String opposing = terms.opposingTerms(reply);
            if (opposing.equals("resident_declined")) { return new Reply("Thank you for offering, but I'll pass.", Optional.empty(), opposing); }
            if (!opposing.isEmpty()) { return withheld(opposing); }
            return new Reply("I could use " + items(asks) + ", if you're willing.", proposed, "exact_owner_share");
        }
        if (newOffer(input) && FreeFoodShare.unsuitable(reply)) {
            return new Reply(ASKS.matcher(said).find() || HANDOVER.matcher(said).find() ? CLARIFY : reply,
                    Optional.empty(), "unbound_terms");
        }
        var numbers = COUNT.matcher(said);
        boolean named = false;
        while (numbers.find()) {
            String word = numbers.group(1);
            String tail = said.substring(numbers.end());
            // Articles before unrelated words ("a kind offer") don't state gift quantities.
            boolean article = word.equals("a") || word.equals("an");
            Optional<Stack> item = asks.stream().filter(stack -> names(tail, stack)).findFirst();
            if (article && item.isEmpty()) { continue; }
            if (item.isEmpty() || item.orElseThrow().count() != StatedPrices.number(word)) {
                return withheld("unbound_spoken_quantity");
            }
            named = true;
        }
        if (named && !RECEIVED.matcher(said).find() && !HANDOVER.matcher(said).find()) { return keep; }
        return new Reply("I could use " + items(asks) + ", if you're willing.", proposed);
    }

    private static Reply handoverInstructions(Optional<AgreementButtons.Offer> original, boolean thankForOffer) {
        if (original.isEmpty()) { return new Reply("I'm waiting for the handover.", Optional.empty(), "original_pending"); }
        var offer = original.orElseThrow();
        String amount = items(offer.ask().playerGives());
        String words = offer.acceptsGroundGift() ? "You can click Agree or drop " + amount + " beside me."
                : "You can click Agree to give me " + amount + " from your inventory.";
        return new Reply(thankForOffer ? "Thank you for offering. " + words : words, Optional.empty(), "original_pending");
    }

    /** Enables an alternative physical handover only for a concrete gift the player themselves offered. */
    static Optional<Stack> offeredForDrop(String input, Optional<ProposedAction> proposed, Optional<FreeFoodShare.Offer> food) {
        var lines = proposed.filter(p -> p.action().equals("take") && p.gives().isEmpty()
                && p.target().isEmpty() && p.place().isEmpty()).flatMap(p -> ActionMenu.asked(p.asks()));
        if (lines.isEmpty() || lines.orElseThrow().size() != 1) { return Optional.empty(); }
        var item = lines.orElseThrow().getFirst();
        if (food.filter(f -> f.key().equals(item.itemKey()) && (f.share() == null
                ? item.count() <= f.total() : item.count() == f.share())).isPresent()) { return Optional.of(item); }
        // A request from the resident alone is not the player's intent to gift a dropped tool.
        String words = normalized(input).strip().replaceFirst("[.!]+$", "");
        var offer = Pattern.compile("(?:i (?:can give you|would like to give you|want to give you|offer you)|"
                + "you can have) (" + StatedPrices.NUMBER + ") " + noun(ActionMenu.words(item.itemKey()))).matcher(words);
        return offer.matches() && StatedPrices.number(offer.group(1)) == item.count() ? Optional.of(item) : Optional.empty();
    }

    private static Reply withheld(String reason) { return new Reply(CLARIFY, Optional.empty(), reason); }

    /** Recognizes an item's name in gift speech, including the bread units printed on its approval. */
    static String noun(String item) {
        String names = Pattern.quote(item) + "s?";
        if (item.equals("bread")) { names += "|(?:loaf|loaves)(?: of bread)?(?! of\\b)"; }
        if (item.endsWith("y")) { names += "|" + Pattern.quote(item.substring(0, item.length() - 1) + "ies"); }
        return "(?:" + names + ")";
    }

    private static boolean names(String text, Stack stack) {
        return Pattern.compile("^" + noun(ActionMenu.words(stack.itemKey())) + "\\b").matcher(text).find();
    }

    /** A simple handover phrase, possibly naming the same settled item and exact quantity. */
    static boolean handoverFollowup(String input, List<Stack> delivered) {
        String heard = normalized(input).strip();
        var handover = HANDOVER_FOLLOWUP.matcher(heard);
        if (!handover.find()) { return false; }
        String rest = heard.substring(handover.end());
        return rest.isBlank() || sameGiftReference(rest, delivered);
    }

    private static boolean sameGiftReference(String words, List<Stack> delivered) {
        String rest = reference(words);
        if (rest.matches("it|them|that|those")) { return true; }
        if (delivered.size() != 1) { return false; }
        Stack stack = delivered.getFirst();
        var counted = COUNT.matcher(rest);
        if (counted.lookingAt()) {
            if (StatedPrices.number(counted.group(1)) != stack.count()) { return false; }
            rest = rest.substring(counted.end());
        }
        String label = items(delivered);
        return rest.matches(noun(ActionMenu.words(stack.itemKey()))) || rest.equals(label.substring(label.indexOf(' ') + 1));
    }

    private static String reference(String words) {
        return words.strip().replaceFirst("[.!?]+$", "").strip()
                .replaceFirst("^(?:the|my|your|this|that|these|those)\\s+", "");
    }

    /** A different named item can disprove a particular receipt; its registry entry cannot prove delivery. */
    private static boolean namesGoods(String words, Predicate<String> knownItem) {
        for (String part : words.split("\\s+(?:and|or|plus)\\s+")) {
            String item = reference(part);
            var count = COUNT.matcher(item);
            if (count.lookingAt()) { item = item.substring(count.end()); }
            if (item.matches("(?:loaf|loaves)(?: of bread)?")) { item = "bread"; }
            if (item.matches("[a-z]+(?: [a-z]+){0,5}") && knownItem.test("minecraft:" + item.replace(' ', '_'))) {
                return true;
            }
        }
        return false;
    }

    /** Ordinary resident wording for an exact completed gift from the player being addressed. */
    public static String thanks(List<Stack> stacks) {
        String what = stacks.size() == 1 && stacks.getFirst().count() == 1
                ? ActionMenu.words(stacks.getFirst().itemKey()) : items(stacks);
        return "Thank you for the " + what + "!";
    }

    /** Renders the same item names and quantities in gift speech and its private consent buttons. */
    static String items(List<Stack> stacks) {
        return stacks.stream().map(stack -> {
            String item = ActionMenu.words(stack.itemKey());
            if (item.equals("bread")) { return stack.count() + (stack.count() == 1 ? " loaf" : " loaves") + " of bread"; }
            return MerchantSale.label(stack.count(), item);
        }).collect(Collectors.joining(" and "));
    }

    /** A new verbal offer cannot reuse an older delivery as proof of receiving these goods. */
    static boolean newOffer(String input) {
        String words = normalized(input);
        return OFFERING.matcher(words).find() && !DELIVERED_QUESTION.matcher(words).find();
    }

    private static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replace('’', '\'');
    }

    private GiftRequestWords() { }
}
