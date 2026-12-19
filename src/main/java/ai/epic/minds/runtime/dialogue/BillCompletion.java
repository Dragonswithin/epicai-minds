package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Fills the empty side of a barter the model proposed half-formed, from what the player actually
 * said and what the resident actually carries, so that Villagers can judge it instead of Minds
 * refusing it unseen.
 *
 * <p>On Modded01 (2026-12-06) Jasper offered "acacia logs, planks, a sapling..." for the maintainer's stone
 * pickaxe, the maintainer answered "acacia logs would be fine", and the model's trade left one side empty, so
 * {@link ActionMenu#resolve} refused it ("it did not say which items"). the maintainer chose "Let Villagers set
 * the count": the player's side is taken from the player's own words ("I do have a stone pickaxe"),
 * and the resident's side is the named good at <em>all</em> it carries. That is never the price: the
 * quote ({@code VillagerTradeQuote}) answers {@code price_too_low} with the most of those goods the
 * player's item pays for, and {@link ConversationActions#completedBill} says only what Villagers
 * judged. A side the model did fill is kept as it is. English only; pure, no state, no I/O.
 */
final class BillCompletion {
    /** The player naming something of their own to trade ("I do have a stone pickaxe", "for my 2 iron ingots"). */
    private static final Pattern PLAYER_HAS = Pattern.compile(
            "\\b(?:i (?:do )?have|i've got|i got|i can give you|i'll give you|for my|my)"
                    + "(?: (" + StatedPrices.NUMBER + "|a|an|one))? ([a-z][a-z ]{0,40}?)"
                    + "(?=[,.!?;]| (?:to|for|that|if|can|could|would|and|you)\\b|$)");
    private static final int MOST_WORDS = 3;

    private BillCompletion() { }

    /**
     * The trade with its empty side filled, or empty when it is no trade, both sides were given, or
     * a missing side cannot be found in the player's words or the resident's goods.
     *
     * @param playerLines the player's lines in this talk, newest first, the current line first
     */
    static Optional<ProposedAction> complete(ProposedAction proposal, List<String> playerLines, ActionMenu menu,
                                             Predicate<String> isItem) {
        if (!"trade".equals(proposal.action()) || playerLines.isEmpty()
                || (!proposal.gives().isEmpty() && !proposal.asks().isEmpty())) {
            return Optional.empty();
        }
        List<ProposedAction.Item> gives = proposal.gives();
        if (gives.isEmpty()) {
            var chosen = carriedNamedIn(playerLines.getFirst(), menu, isItem);
            if (chosen.isEmpty()) {
                return Optional.empty();
            }
            gives = List.of(chosen.orElseThrow());
        }
        List<ProposedAction.Item> asks = proposal.asks();
        if (asks.isEmpty()) {
            var offered = playerOffer(playerLines, isItem);
            if (offered.isEmpty()) {
                return Optional.empty();
            }
            asks = List.of(offered.orElseThrow());
        }
        return Optional.of(new ProposedAction("trade", proposal.place(), proposal.target(), gives, asks));
    }

    /** A good the line names that the resident carries, at all it carries ({@code VillagerTradeQuote} scales it down). */
    private static Optional<ProposedAction.Item> carriedNamedIn(String line, ActionMenu menu, Predicate<String> isItem) {
        List<String> words = words(line);
        for (int size = MOST_WORDS; size >= 1; size--) {
            for (int start = 0; start + size <= words.size(); start++) {
                String phrase = String.join(" ", words.subList(start, start + size));
                var key = SpokenTradeStock.item(phrase, isItem);
                if (key.isPresent() && menu.carries(key.orElseThrow()) > 0) {
                    return Optional.of(new ProposedAction.Item(ActionMenu.words(key.orElseThrow()),
                            Math.min(ProposedAction.MAX_COUNT, menu.carries(key.orElseThrow()))));
                }
            }
        }
        return Optional.empty();
    }

    /** The newest thing of their own the player named, with the count they said (one when they said none). */
    private static Optional<ProposedAction.Item> playerOffer(List<String> playerLines, Predicate<String> isItem) {
        for (String line : playerLines) {
            var match = PLAYER_HAS.matcher(line.toLowerCase(Locale.ROOT).replace('’', '\''));
            while (match.find()) {
                var key = SpokenTradeStock.item(match.group(2).strip(), isItem);
                if (key.isPresent()) {
                    String amount = match.group(1);
                    int count = amount == null || amount.equals("a") || amount.equals("an") ? 1 : StatedPrices.number(amount);
                    return Optional.of(new ProposedAction.Item(ActionMenu.words(key.orElseThrow()), Math.max(1, count)));
                }
            }
        }
        return Optional.empty();
    }

    private static List<String> words(String line) {
        List<String> words = new ArrayList<>();
        for (String word : line.toLowerCase(Locale.ROOT).replace('’', '\'').split("[^a-z]+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words;
    }
}
