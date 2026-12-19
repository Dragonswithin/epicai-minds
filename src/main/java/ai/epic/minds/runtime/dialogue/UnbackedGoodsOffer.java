package ai.epic.minds.runtime.dialogue;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Finds a resident's reply sentence that offers counted goods of its own ("I can spare 2 wheat if
 * you'd take it") when the reply carries no proposal, so nothing stands behind the terms.
 *
 * <p>Prices and trades are Villagers' to judge; a resident may put terms only through a proposal
 * ({@code ResidentActionPort.quote} before the player is asked). An offer made only in words was
 * accepted by the maintainer on Modded01 (2026-12-06) and refused a turn later, after he had agreed. the maintainer chose
 * to catch and reword such a sentence at once: {@link DialogueTurns} replaces it with {@link #HONEST}.
 * {@code StatedPrices.unbackedBid} covers a bid in the resident's money; this covers goods. A count
 * and a known item are both required, so "I can give you a hand" or uncounted chatter is left alone.
 * Pure: no state, no I/O; English only, as all player-facing checks are.
 */
final class UnbackedGoodsOffer {
    /** What the resident says instead of terms it has not put to Villagers. */
    static final String HONEST = "I'd have to work out a fair trade first.";
    private static final Pattern OFFER = Pattern.compile(
            "\\bi(?: can| could| will|'ll| would|'d)(?: happily| gladly| easily)? (?:spare|give|offer|trade|let you have|part with|hand over)"
                    + "(?: you)? (" + StatedPrices.NUMBER + ") ([a-z][a-z ]{0,40}?)"
                    + "(?= (?:for|if|in (?:return|exchange)|as (?:payment|thanks))\\b|[,.!?;]|$)");

    private UnbackedGoodsOffer() { }

    /** The first sentence of {@code reply} that offers counted, known goods; questions are skipped. */
    static Optional<String> sentence(String reply, Predicate<String> isItem) {
        for (String original : reply.split("(?<=[.!?;])")) {
            String lower = original.toLowerCase(Locale.ROOT).replace('’', '\'');
            if (lower.stripTrailing().endsWith("?")) {
                continue;
            }
            var match = OFFER.matcher(lower);
            while (match.find()) {
                if (SpokenTradeStock.item(match.group(2).strip(), isItem).isPresent()) {
                    return Optional.of(original.strip());
                }
            }
        }
        return Optional.empty();
    }
}
