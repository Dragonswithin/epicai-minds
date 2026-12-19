package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** Thanks for goods stands only for goods received; otherwise it thanks for the offer. */
final class ThanksForGoodsTest {
    private static final Predicate<String> ITEMS =
            Set.of("minecraft:bread", "minecraft:dirt", "minecraft:stone_hoe")::contains;

    @Test
    void thanksForPromisedBreadBecomesThanksForTheOffer() {
        // Modded01, 2026-12-06: Sam only said he would give bread.
        assertEquals("Thanks again for your offer of bread. Nothing pressing, though.",
                ThanksForGoods.checked("Thanks again for the bread. Nothing pressing, though.", List.of(), List.of(), ITEMS));
        assertEquals("Thank you for your offer of bread and the hoe offer, we'll talk again.",
                ThanksForGoods.checked("Thank you for the bread and the hoe offer, we'll talk again.", List.of(), List.of(), ITEMS));
    }

    @Test
    void goodsDeliveredNowOrRememberedAsGivenAreThankedAsTheyAre() {
        String reply = "Thank you for the dirt!";
        assertEquals(reply, ThanksForGoods.checked(reply, List.of(),
                List.of(new ResidentActionPort.Stack("minecraft:dirt", 1)), ITEMS));
        assertEquals("Thanks again for the bread.", ThanksForGoods.checked("Thanks again for the bread.",
                List.of("Sam gave me 4 bread."), List.of(), ITEMS));
    }

    @Test
    void thanksForKindnessHelpOrUnknownThingsIsLeftAlone() {
        for (String reply : List.of("Thanks for the help.", "Thank you for your kindness.", "Thanks, friend.",
                "Thank you for the offer of a hoe.")) {
            assertEquals(reply, ThanksForGoods.checked(reply, List.of(), List.of(), ITEMS));
        }
    }
}
