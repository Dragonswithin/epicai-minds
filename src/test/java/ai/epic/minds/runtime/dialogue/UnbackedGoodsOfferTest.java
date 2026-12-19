package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** Goods offered only in words, with no proposal behind them, are found; ordinary talk is not. */
final class UnbackedGoodsOfferTest {
    private static final Predicate<String> ITEMS =
            Set.of("minecraft:wheat", "minecraft:bread", "minecraft:carrot", "minecraft:stone_hoe")::contains;

    @Test
    void vancesSpokenWheatOfferIsFound() {
        // Modded01, 2026-12-06: offered in words, then refused once Sam agreed.
        String reply = "That's kind of you, friend. A stone hoe's just what I need. I can't pay emeralds right now, "
                + "but I can spare 2 wheat if you'd take it, or I'd gladly take it as the favour it is.";
        assertEquals(Optional.of("I can't pay emeralds right now, but I can spare 2 wheat if you'd take it, "
                + "or I'd gladly take it as the favour it is."), UnbackedGoodsOffer.sentence(reply, ITEMS));
    }

    @Test
    void otherCountedOffersOfKnownGoodsAreFound() {
        for (String reply : java.util.List.of("I'll give you three carrots for it.", "I could offer 4 bread in return.",
                "I'd happily part with two wheat for that hoe.")) {
            assertTrue(UnbackedGoodsOffer.sentence(reply, ITEMS).isPresent(), reply);
        }
    }

    @Test
    void uncountedHelpQuestionsAndUnknownThingsAreLeftAlone() {
        for (String reply : java.util.List.of("I can give you a hand with that.", "Could I offer you 2 bread?",
                "I can spare some time tomorrow.", "I'll give you 2 minutes to decide.", "A stone hoe would help me.")) {
            assertTrue(UnbackedGoodsOffer.sentence(reply, ITEMS).isEmpty(), reply);
        }
    }
}
