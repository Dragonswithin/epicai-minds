package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Replays the player's the test server lines through the normal dialogue entry point with controlled resident replies. */
final class FoodGiftInvitationTest extends DialogueActionFixture {
    private static final String GIFT = "I can give you some bread if you are hard up on coin.";
    private static final ProposedAction ASK = new ProposedAction("trade", "", "", List.of(),
            List.of(new ProposedAction.Item("bread", 1)));

    @Test
    void aNewOneSidedBreadOfferGetsItsOwnExactConsentAfterBarterTalk() {
        servesFoodRegistry = true;
        purse(0);
        service.open(player, entity);
        reply("I would love to trade rabbits for some bread I have if that works for you.",
                "How much bread did you have in mind?", null);
        assertTrue(approvals.shown.isEmpty());
        reply(GIFT, "A loaf would be welcome.", ASK);
        var offer = approvals.shown.get(player).offer();
        assertTrue(requests.getLast().context().contains("this_players_food_offer"));
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), offer.ask().playerGives());
        assertTrue(offer.ask().residentGives().isEmpty());
        assertFalse(offer.acceptsGroundGift());
        reply("deal", "Thank you for offering.", null);
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.click(target, false));
        assertTrue(port.submitted.isEmpty());
        assertFalse(approvals.click(target, true));
    }

    @Test
    void aChangedPurseOrAnUnconfirmedBillCannotIssueTheGift() {
        servesFoodRegistry = true;
        purse(0);
        service.open(player, entity);
        service.say(player, entity, "I can give you some bread if you are out of coin.");
        drain();
        purse(1);
        complete("A loaf would be welcome.", ASK);
        assertTrue(approvals.shown.isEmpty());
        purse(0);
        reply(GIFT, "I'll pay you later.", ASK);
        reply(GIFT, "No thanks.", ASK);
        reply(GIFT, "Three loaves, please.", new ProposedAction("trade", "", "", List.of(),
                List.of(new ProposedAction.Item("rabbit", 3))));
        assertTrue(port.offered.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void unspecifiedQuantityLetsThePlayerChooseOnTheResidentsExactRequest() {
        servesFoodRegistry = true;
        purse(1);
        service.open(player, entity);
        reply(GIFT, "I could use two loaves.", new ProposedAction("take", "", "", List.of(),
                List.of(new ProposedAction.Item("bread", 2))));
        assertEquals("published I have 1 emerald. Could I have 2 loaves of bread as a gift?", order.getLast());
        var ask = approvals.shown.get(player).offer().ask();
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 2)), ask.playerGives());
        assertTrue(port.submitted.isEmpty());
        assertTrue(approvals.click(target, true));
        drain();
        assertEquals(List.of(ask), port.submitted);
        assertFalse(approvals.click(target, true));
    }

    @Test
    void anExactTakeCanAcknowledgeLackingCoinWhileARealCounterpriceStillBlocksIt() {
        servesFoodRegistry = true;
        purse(0);
        service.open(player, entity);
        var take = new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item("bread", 1)));
        reply(GIFT, "I will take one loaf in exchange for my rabbit.", take);
        reply(GIFT, "I could take it for a rabbit.", take);
        assertTrue(port.offered.isEmpty());
        reply(GIFT, "No coin on me. One loaf will do.", take);
        assertEquals(List.of(new ResidentActionPort.Stack("minecraft:bread", 1)),
                approvals.shown.get(player).offer().ask().playerGives());
        assertTrue(port.submitted.isEmpty());
    }

    private void purse(int coins) {
        port.carriedPrices = Optional.of(new ResidentActionPort.Prices("minecraft:emerald", coins, List.of(), List.of()));
    }

    private void reply(String input, String words, ProposedAction action) {
        service.say(player, entity, input);
        drain();
        complete(words, action);
    }

    private void complete(String words, ProposedAction action) {
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), words, Optional.ofNullable(action)));
        drain();
    }

    private void drain() {
        while (!callbacks.isEmpty()) { callbacks.removeFirst().run(); }
    }
}
