package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Offer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/** A half-formed barter is filled from the player's words and the resident's goods, never with a chosen count. */
final class BillCompletionTest {
    private static final Predicate<String> ITEMS = Set.of("minecraft:acacia_log", "minecraft:acacia_planks",
            "minecraft:stone_pickaxe", "minecraft:dirt", "minecraft:iron_ingot")::contains;
    private static final ActionMenu JASPER = new ActionMenu(
            new Offer(EnumSet.of(Kind.TRADE), Map.of(), List.of(), Optional.empty()),
            new ActionSenses(Map.of("minecraft:acacia_log", 12, "minecraft:dirt", 30), List.of()),
            Optional.empty(), Optional.empty());
    // Modded01, 2026-12-06, newest first.
    private static final List<String> SAM = List.of("acacia logs would be fine.",
            "I do have a stone pickaxe, can you trade me anything for it?", "My mistake, I'm new here anything need done");

    @Test
    void jaspersEmptySidesAreFilledFromSamsWordsWithAllTheLogsHeCarries() {
        var completed = BillCompletion.complete(trade(List.of(), List.of()), SAM, JASPER, ITEMS).orElseThrow();
        assertEquals(List.of(new ProposedAction.Item("acacia log", 12)), completed.gives(),
                "all he carries: Villagers' quote scales it down to what the pickaxe pays for");
        assertEquals(List.of(new ProposedAction.Item("stone pickaxe", 1)), completed.asks());
        var request = assertInstanceOf(ActionMenu.Resolution.Request.class, JASPER.resolve(completed));
        assertEquals(List.of(new Stack("minecraft:acacia_log", 12)), request.residentGives());
        assertEquals(List.of(new Stack("minecraft:stone_pickaxe", 1)), request.playerGives());
    }

    @Test
    void aSideTheModelFilledIsKept() {
        var given = trade(List.of(new ProposedAction.Item("acacia log", 4)), List.of());
        var completed = BillCompletion.complete(given, SAM, JASPER, ITEMS).orElseThrow();
        assertEquals(given.gives(), completed.gives());
        assertEquals(List.of(new ProposedAction.Item("stone pickaxe", 1)), completed.asks());
        assertEquals(List.of(new ProposedAction.Item("iron ingot", 2)), BillCompletion.complete(
                trade(List.of(new ProposedAction.Item("dirt", 5)), List.of()), List.of("for my two iron ingots"),
                JASPER, ITEMS).orElseThrow().asks());
    }

    @Test
    void nothingIsInventedWhenTheWordsOrGoodsAreNotThere() {
        assertTrue(BillCompletion.complete(trade(List.of(), List.of()), List.of("planks would do", "I have a stone pickaxe"),
                JASPER, ITEMS).isEmpty(), "he carries no planks");
        assertTrue(BillCompletion.complete(trade(List.of(), List.of()), List.of("acacia logs would be fine"),
                JASPER, ITEMS).isEmpty(), "the player never named their own item");
        assertTrue(BillCompletion.complete(new ProposedAction("take", "", "", List.of(), List.of()), SAM, JASPER, ITEMS).isEmpty());
        var whole = trade(List.of(new ProposedAction.Item("dirt", 3)), List.of(new ProposedAction.Item("stone pickaxe", 1)));
        assertTrue(BillCompletion.complete(whole, SAM, JASPER, ITEMS).isEmpty(), "a whole bill is left to its owner");
    }

    private static ProposedAction trade(List<ProposedAction.Item> gives, List<ProposedAction.Item> asks) {
        return new ProposedAction("trade", "", "", gives, asks);
    }
}
