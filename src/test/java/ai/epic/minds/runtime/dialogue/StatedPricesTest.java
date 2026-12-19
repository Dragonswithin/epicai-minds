package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link StatedPrices}: a price a reply states for something the code prices this
 * turn (a telling for pay, a hire, a sale from the store) is mended to the code's figure where it
 * can only be one, its sentence dropped where it cannot, and left alone when the player said that
 * number or the figure is one bargained over. Pure: no server, model or owner.
 */
final class StatedPricesTest {
    private static final List<PaidTalk.Offer> GARRICK = List.of(new PaidTalk.Offer(UUID.randomUUID(), "Garrick", 1, 3, java.time.Instant.EPOCH));

    @Test
    void aTellingForPayIsSaidAtTheCodesPriceWhateverTheReplySaid() {
        StatedPrices.Checked checked = StatedPrices.checked("One emerald for talk about Garrick? You drive a hard "
                + "bargain, traveller. Two emeralds, and I will tell you what I know.",
                "Three emeralds for a bit of talk? Too dear. Tell me for one.", GARRICK, Optional.empty());

        assertEquals(Optional.of("Three emeralds for talk about Garrick? You drive a hard bargain, traveller. Three "
                + "emeralds, and I will tell you what I know."), checked.text(), "a telling's price is never bargained");
        assertEquals(List.of(new StatedPrices.Correction("for_pay", 1, 3, false),
                new StatedPrices.Correction("for_pay", 2, 3, false)), checked.corrections());
        assertEquals(Optional.of("Three emeralds it is, then, for what I know of Garrick."), StatedPrices.checked(
                "Two emeralds it is, then, for what I know of Garrick.", "I will give you two emeralds.", GARRICK,
                Optional.empty()).text(), "the player's own figure is mended too: the consent asks three");

        assertEquals(Optional.of("I know something of Garrick, and it will cost you 3 emeralds."),
                StatedPrices.checked("I know something of Garrick, and it will cost you 5 emeralds.", "Who is Garrick?",
                        GARRICK, Optional.empty()).text(), "digits stay digits");
        StatedPrices.Checked right = StatedPrices.checked("Garrick? Three emeralds.", "Hello.", GARRICK, Optional.empty());
        assertEquals(Optional.of("Garrick? Three emeralds."), right.text());
        assertTrue(right.corrections().isEmpty());
    }

    @Test
    void aWageIsTheCodesForTheMinutesNamedAndASentenceItCannotPlaceIsDropped() {
        ActionMenu menu = menu(Optional.of(new HireOffer("minecraft:emerald", List.of(new HireTerms("guard", 6, 1),
                new HireTerms("porter", 10, 2)), Map.of(), 30)), Optional.empty(), Optional.empty());

        assertEquals(Optional.of("I will guard you for twelve minutes at two emeralds. Shall we?"),
                StatedPrices.checked("I will guard you for twelve minutes at three emeralds. Shall we?", "Hire you?",
                        List.of(), Optional.of(menu)).text());
        StatedPrices.Checked unplaced = StatedPrices.checked("Good day. My wage is nine emeralds. Shall we?", "Hire you?",
                List.of(), Optional.of(menu));
        assertEquals(Optional.of("Good day. Shall we?"), unplaced.text(), "two works and no minutes: no one figure");
        assertTrue(unplaced.corrections().getFirst().dropped());
        assertEquals(Optional.of("Six minutes as a guard is one emerald."), StatedPrices.checked(
                "Six minutes as a guard is one emerald.", "Hire you?", List.of(), Optional.of(menu)).text());
        assertEquals(Optional.of("Not nine emeralds, one emerald for six minutes as a guard."), StatedPrices.checked(
                "Not nine emeralds, one emerald for six minutes as a guard.", "Nine emeralds to guard me?", List.of(),
                Optional.of(menu)).text(), "the player's figure beside the code's own is a quotation");
        assertEquals(Optional.of("Six minutes as a guard is one emerald."), StatedPrices.checked(
                "Six minutes as a guard is nine emeralds.", "Nine emeralds to guard me?", List.of(),
                Optional.of(menu)).text(), "the player's figure alone is no quotation");
    }

    @Test
    void aStoreSaleIsCheckedButTheResidentsOwnBargainingIsNot() {
        Prices store = new Prices("minecraft:emerald", 0, List.of(new Terms("minecraft:bread", 3, 1, 9)), List.of());
        Prices own = new Prices("minecraft:emerald", 4, List.of(new Terms("minecraft:wool", 2, 1, 6)), List.of());
        ActionMenu menu = menu(Optional.empty(), Optional.of(store), Optional.of(own));

        assertEquals(Optional.of("The village can spare bread: six bread for two emeralds."), StatedPrices.checked(
                "The store has bread: six bread for five emeralds.", "Any bread?", List.of(), Optional.of(menu)).text());
        assertEquals(Optional.of("Three bread for one emerald."), StatedPrices.checked("Three bread for two emeralds.",
                "Any bread?", List.of(), Optional.of(menu)).text(), "so many loaves are one price, not any lot's");
        StatedPrices.Checked haggled = StatedPrices.checked("For you, wool is three emeralds a pair.", "Wool?", List.of(),
                Optional.of(menu));
        assertEquals(Optional.of("For you, wool is three emeralds a pair."), haggled.text(), "its own price may be haggled");
        assertTrue(haggled.corrections().isEmpty());
    }

    @Test
    void aHaggleThatSaysYouKnowIsNotTakenForATelling() {
        StatedPrices.Checked haggled = StatedPrices.checked("You know, for that saddle of yours I would give five "
                + "emeralds.", "Would you buy my saddle?", GARRICK, Optional.empty());
        assertEquals(Optional.of("You know, for that saddle of yours I would give five emeralds."), haggled.text());
        assertTrue(haggled.corrections().isEmpty());
    }

    @Test
    void aReplyWithNothingLeftIsNotSaidAndOneWithNoFixedPriceIsUntouched() {
        ActionMenu menu = menu(Optional.of(new HireOffer("minecraft:emerald", List.of(new HireTerms("guard", 6, 1),
                new HireTerms("porter", 10, 2)), Map.of(), 30)), Optional.empty(), Optional.empty());
        assertEquals(Optional.empty(), StatedPrices.checked("My wage is nine emeralds.", "Hire you?", List.of(),
                Optional.of(menu)).text());
        assertEquals(Optional.of("Seven emeralds, and not one fewer."), StatedPrices.checked(
                "Seven emeralds, and not one fewer.", "Price?", List.of(), Optional.empty()).text());
    }

    @Test
    void explicitStoreEachUsesTheOwnerLotEvenWhenTheResidentAlsoTradesSeeds() {
        Prices store = new Prices("minecraft:emerald", 0,
                List.of(new Terms("minecraft:wheat_seeds", 26, 1, 60)), List.of());
        Prices own = new Prices("minecraft:emerald", 0, List.of(),
                List.of(new Terms("minecraft:wheat_seeds", 1, 1, 4)));
        var menu = menu(Optional.empty(), Optional.of(store), Optional.of(own));
        var checked = StatedPrices.checked("The store's wheat seeds go for one emerald each. Only asking?",
                "What is your actual village-store price for wheat seeds?", List.of(), Optional.of(menu));
        assertEquals(Optional.of("The village's wheat seeds go for one emerald per 26 wheat seeds. Only asking?"),
                checked.text());
        assertEquals(List.of(new StatedPrices.Correction("store_unit", 1, 1, false)), checked.corrections());
        assertEquals(Optional.of("My wheat seeds go for three emeralds each."), StatedPrices.checked(
                "My wheat seeds go for three emeralds each.", "Your own seeds?", List.of(), Optional.of(menu)).text());
    }

    @Test
    void unitCorrectionKeepsSingleItemPricesAndDropsAmbiguousCombinedGoods() {
        Prices store = new Prices("minecraft:emerald", 0, List.of(
                new Terms("minecraft:wheat_seeds", 26, 1, 60), new Terms("minecraft:bread", 3, 1, 9),
                new Terms("minecraft:book", 1, 2, 4)), List.of());
        var menu = menu(Optional.empty(), Optional.of(store), Optional.empty());
        assertEquals(Optional.of("The village's books go for two emeralds each."), StatedPrices.checked(
                "The store's books go for three emeralds each.", "Book price?", List.of(), Optional.of(menu)).text());
        assertEquals(Optional.of("The village's wheat seeds go for one emerald per 26 wheat seeds."), StatedPrices.checked(
                "The store's wheat seeds go for two emeralds apiece.", "Seed price?", List.of(), Optional.of(menu)).text());
        var ambiguous = StatedPrices.checked("The store's wheat seeds and bread are one emerald each. Ask me later.",
                "Prices?", List.of(), Optional.of(menu));
        assertEquals(Optional.of("Ask me later."), ambiguous.text());
        assertTrue(ambiguous.corrections().getFirst().dropped());
    }

    @Test
    void explicitStoreCountCorrectionPreservesTheExistingQuotationAndPaidTalkPriority() {
        Prices store = new Prices("minecraft:emerald", 0,
                List.of(new Terms("minecraft:wheat_seeds", 26, 1, 60)), List.of());
        Prices own = new Prices("minecraft:emerald", 0, List.of(),
                List.of(new Terms("minecraft:wheat_seeds", 1, 1, 4)));
        var menu = menu(Optional.empty(), Optional.of(store), Optional.of(own));
        assertEquals(Optional.of("The village can spare 26 wheat seeds for one emerald."), StatedPrices.checked(
                "The store has 26 wheat seeds for two emeralds.", "Prices?", List.of(), Optional.of(menu)).text());
        String quote = "The store has 26 wheat seeds: not two emeralds, one emerald.";
        assertEquals(Optional.of("The village can spare 26 wheat seeds: not two emeralds, one emerald."), StatedPrices.checked(quote, "Two emeralds?", List.of(), Optional.of(menu)).text());
        assertEquals(Optional.of("I will tell you of Garrick and the store's wheat seeds for three emeralds each."),
                StatedPrices.checked("I will tell you of Garrick and the store's wheat seeds for one emerald each.",
                        "Garrick?", GARRICK, Optional.of(menu)).text());
    }

    private static ActionMenu menu(Optional<HireOffer> hire, Optional<Prices> store, Optional<Prices> own) {
        return new ActionMenu(new ResidentActionPort.Offer(EnumSet.allOf(Kind.class), Map.of(), List.of("home"),
                Optional.empty()), new ActionSenses(Map.of(), List.of()), Optional.empty(), Optional.empty(), own, store,
                Optional.empty(), hire);
    }
}
