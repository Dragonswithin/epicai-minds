package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Checks that the displayed English quantities identify only the player's original free bread offer. */
final class BreadGiftTermsTest {
    private static final String BREAD = "minecraft:bread";

    @Test void singularAndPluralBreadUnitsResolveToTheirExactOriginalOffer() {
        var offer = FreeFoodShare.offered("I have four loaves of bread to share.", BREAD::equals).orElseThrow();
        for (int amount : List.of(1, 2)) {
            String named = amount == 1 ? "one loaf of bread" : "two loaves of bread";
            var exact = List.of(new ProposedAction.Item(BREAD, amount));
            var proposal = FreeFoodShare.proposed(offer, named + " would be plenty.").orElseThrow();
            assertEquals(exact, proposal.asks());
            assertEquals(amount, FreeFoodShare.clarified(offer, named + " sure.").orElseThrow().share());
            assertEquals(Optional.of(new ResidentActionPort.Stack(BREAD, amount)),
                    GiftRequestWords.offeredForDrop("I can give you " + named + ".", Optional.of(proposal), Optional.empty()));
        }
    }

    @Test void mixedGoodsRefusalsAndAnUnrelatedToolCannotClaimAnAccidentalDrop() {
        var offer = FreeFoodShare.offered("I have four loaves of bread to share.", BREAD::equals).orElseThrow();
        for (String reply : List.of("One loaf of bread and a pickaxe would be plenty.",
                "No thanks. Two loaves of bread would be plenty.", "I could use a loaf of cake.",
                "Five loaves of bread would be plenty.")) {
            assertTrue(FreeFoodShare.proposed(offer, reply).isEmpty(), reply);
        }
        var pickaxe = new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("minecraft:stone_pickaxe", 1)));
        assertTrue(GiftRequestWords.offeredForDrop("I can give you one loaf of bread.",
                Optional.of(pickaxe), Optional.of(offer)).isEmpty());
    }
}
