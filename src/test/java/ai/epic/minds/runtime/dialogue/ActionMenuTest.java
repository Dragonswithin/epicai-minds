package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ActionMenu.Resolution;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Offer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import com.google.gson.JsonObject;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for what {@link ActionMenu} shows a model and how it judges a proposal.
 *
 * <p>The menus here are built from hand-made offers and senses: a farmer carrying bread and wheat
 * seeds who sees a zombie and, nearer, a skeleton, with or without a price list. Nothing is
 * submitted and no provider is read; these checks say nothing about what Villagers itself would
 * accept or what it would ask.
 */
final class ActionMenuTest {
    private static final UUID ZOMBIE = UUID.randomUUID();
    private static final UUID SKELETON = UUID.randomUUID();
    private static final ActionSenses SENSES = new ActionSenses(carried(),
            List.of(new ActionSenses.Hostile(SKELETON, "minecraft:skeleton", 4.0),
                    new ActionSenses.Hostile(ZOMBIE, "minecraft:zombie", 9.0)));

    @Test
    void eachNonGoodsCostExplainsTheActualPrivateChatChoice() {
        var recipe = new ResidentActionPort.CraftTerms("minecraft:bread", 1, 2, 1,
                List.of(new Stack("minecraft:wheat", 3)), 1200);
        var craft = new ResidentActionPort.CraftOffer("minecraft:emerald", List.of(recipe), Optional.empty());
        var hire = new ResidentActionPort.HireOffer("minecraft:emerald",
                List.of(new ResidentActionPort.HireTerms("porter", 1, 2)), Map.of(), 5);
        JsonObject actions = new ActionMenu(offer(EnumSet.allOf(Kind.class), Map.of(), List.of()), SENSES,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(craft),
                Optional.of(hire)).context().getAsJsonObject("you_can_do");
        for (Kind kind : List.of(Kind.TAKE, Kind.CRAFT_TO_ORDER, Kind.HIRE, Kind.PLANT, Kind.PLACE_BLOCKS)) {
            var entry = actions.get(kind.word());
            String instructions = entry.isJsonObject() ? entry.getAsJsonObject().get("how").getAsString() : entry.getAsString();
            assertTrue(instructions.contains("[Agree]") && !instructions.contains("right-click"), kind.word() + " " + instructions);
        }
    }

    @Test
    void merchantGoodsArePricesForDiscussionWhileTheWindowIsUnavailable() {
        var prices = new ResidentActionPort.Prices("minecraft:emerald", 4,
                List.of(new ResidentActionPort.Terms("minecraft:bread", 3, 1, 2)), List.of());
        JsonObject context = new ActionMenu(offer(EnumSet.allOf(Kind.class), Map.of(), List.of()), SENSES,
                Optional.empty(), Optional.empty(), Optional.of(prices), Optional.of(prices)).context();
        for (Kind kind : List.of(Kind.TRADE, Kind.SELL_FROM_STORE)) {
            assertFalse(context.getAsJsonObject("you_can_do").has(kind.word()), kind.word());
            assertTrue(context.getAsJsonObject("you_cannot_do_now").get(kind.word()).getAsString().contains("merchant"));
        }
        JsonObject quotes = context.getAsJsonObject("goods_prices");
        assertEquals(3, quotes.getAsJsonObject("trade").getAsJsonArray("what_you_offer")
                .get(0).getAsJsonObject().get("count").getAsInt());
        assertEquals(1, quotes.getAsJsonObject("sell_from_store").getAsJsonArray("available_from_shared_supplies")
                .get(0).getAsJsonObject().get("price").getAsInt());
    }

    @Test
    void everyActionWordBelongsToAResidentRequestOrASpecificConversationGesture() {
        List<String> words = new java.util.ArrayList<>(List.of(ProposedAction.NONE, ProposedAction.STOP, ProposedAction.OPEN_GIFT));
        for (Kind kind : Kind.values()) {
            words.add(kind.word());
        }
        assertEquals(java.util.Set.copyOf(ProposedAction.WORDS), java.util.Set.copyOf(words));
    }

    @Test
    void contextListsWhatCanBeDoneWithItsChoicesAndWhatCannotWithAPlainReason() {
        JsonObject context = menu(offer(EnumSet.complementOf(EnumSet.of(Kind.DEFEND, Kind.TAKE)),
                Map.of(Kind.DEFEND, "kind_disabled", Kind.TAKE, "on_duty"), List.of("home", "the village bell")),
                SENSES, Optional.of("following them"), Optional.of("walking to home: done")).context();

        JsonObject can = context.getAsJsonObject("you_can_do");
        assertEquals("[\"home\",\"the village bell\"]", can.getAsJsonObject("go_to").get("place").toString());
        assertEquals("[\"skeleton\",\"zombie\"]", can.getAsJsonObject("fight").get("target").toString());
        assertTrue(can.has("follow") && can.has("stay") && can.has("come_here") && can.has("give") && !can.has("trade"));
        assertEquals("stop following them", can.get("stop").getAsString());
        JsonObject cannot = context.getAsJsonObject("you_cannot_do_now");
        assertEquals("residents here are not allowed to", cannot.get("defend").getAsString());
        assertEquals("on guard duty", cannot.get("take").getAsString());
        assertEquals("following them", context.getAsJsonObject("owner_request_in_progress").get("intent").getAsString());
        assertEquals("walking to home: done", context.get("last_thing_you_did_for_them").getAsString());
        assertFalse(context.toString().contains("minecraft:"), "the model reads words, never keys");
    }

    @Test
    void theOperatorSummarySaysWhatWasOfferedAndWhyTheRestWasNot() {
        String summary = menu(offer(EnumSet.of(Kind.FOLLOW, Kind.TAKE), Map.of(Kind.DEFEND, "kind_disabled"),
                List.of("home")), SENSES, Optional.empty(), Optional.empty()).summary();
        assertTrue(summary.startsWith("offered=follow,take withheld=stay:unavailable,"), summary);
        assertTrue(summary.contains("defend:kind_disabled"), summary);
    }

    @Test
    void anActionWithNothingToChooseFromIsListedAsImpossible() {
        JsonObject context = menu(offer(EnumSet.allOf(Kind.class), Map.of(), List.of()), ActionSenses.NOTHING,
                Optional.empty(), Optional.empty()).context();

        JsonObject cannot = context.getAsJsonObject("you_cannot_do_now");
        assertEquals("you know no place to go", cannot.get("go_to").getAsString());
        assertEquals("you carry nothing", cannot.get("give").getAsString());
        assertTrue(cannot.get("trade").getAsString().contains("merchant"));
        assertEquals("you see nothing hostile", cannot.get("fight").getAsString());
        assertFalse(context.getAsJsonObject("you_can_do").has("stop"));
        assertFalse(context.has("owner_request_in_progress"));
    }

    @Test
    void aProposalBecomesARequestOnlyForWhatIsOfferedListedCarriedOrSeen() {
        ActionMenu menu = menu(offer(EnumSet.complementOf(EnumSet.of(Kind.DEFEND)), Map.of(Kind.DEFEND, "asleep"),
                List.of("home", "the village bell")), SENSES, Optional.empty(), Optional.empty());

        assertEquals(new Resolution.Request(Kind.FOLLOW, Optional.empty(), Optional.empty(), List.of(), List.of()),
                menu.resolve(proposal("follow", "", "")));
        assertEquals(new Resolution.Request(Kind.GO_TO, Optional.of("the village bell"), Optional.empty(), List.of(), List.of()),
                menu.resolve(proposal("go_to", "The Village Bell", "")));
        assertEquals("it knows no such place", refusal(menu.resolve(proposal("go_to", "the moon", ""))));
        assertEquals(new Resolution.Request(Kind.LEAD, Optional.of("home"), Optional.empty(), List.of(), List.of()),
                menu.resolve(proposal("lead", "Home", "")), "showing the way names an offered place as a walk does");
        assertEquals(Optional.of(ZOMBIE), request(menu.resolve(proposal("fight", "", "zombie"))).target());
        assertEquals(Optional.of(SKELETON), request(menu.resolve(proposal("fight", "", ""))).target(),
                "with no target named, the nearest hostile");
        assertEquals("it sees nothing like that to fight", refusal(menu.resolve(proposal("fight", "", "dragon"))));
        assertEquals("asleep", refusal(menu.resolve(proposal("defend", "", ""))));
        assertEquals("there was nothing to stop", refusal(menu.resolve(proposal("stop", "", ""))));
        assertEquals("that is not something a resident does", refusal(menu.resolve(proposal("dance", "", ""))));
        assertInstanceOf(Resolution.Stop.class, menu(offer(EnumSet.allOf(Kind.class), Map.of(), List.of()), SENSES,
                Optional.of("following them"), Optional.empty()).resolve(proposal("stop", "", "")));
    }

    @Test
    void itemLinesAreMatchedToWhatIsCarriedAndLoweredToItsCount() {
        ActionMenu menu = menu(offer(EnumSet.allOf(Kind.class), Map.of(), List.of()), SENSES, Optional.empty(),
                Optional.empty());

        Resolution.Request give = request(menu.resolve(new ProposedAction("give", "", "",
                List.of(new ProposedAction.Item("Wheat Seeds", 3), new ProposedAction.Item("bread", 40)), List.of())));
        assertEquals(List.of(new Stack("minecraft:wheat_seeds", 3), new Stack("minecraft:bread", 6)), give.residentGives());
        assertTrue(give.playerGives().isEmpty());

        Resolution.Request trade = request(menu.resolve(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("bread", 2)), List.of(new ProposedAction.Item("iron ingot", 1)))));
        assertEquals(List.of(new Stack("minecraft:iron_ingot", 1)), trade.playerGives());
        assertEquals(Kind.TRADE, trade.kind());

        assertEquals("it carries no emerald", refusal(menu.resolve(new ProposedAction("give", "", "",
                List.of(new ProposedAction.Item("emerald", 1)), List.of()))));
        assertEquals("it did not say which items", refusal(menu.resolve(proposal("give", "", ""))));
        assertEquals("it did not say which items", refusal(menu.resolve(new ProposedAction("trade", "", "",
                List.of(new ProposedAction.Item("bread", 1)), List.of()))));
        assertEquals("it could not name what it wanted", refusal(menu.resolve(new ProposedAction("take", "", "", List.of(),
                List.of(new ProposedAction.Item("some gold!", 1))))));
        assertEquals("it did not say which items", refusal(menu.resolve(new ProposedAction("give", "", "",
                List.of(new ProposedAction.Item("bread", 1), new ProposedAction.Item("bread", 2)), List.of()))),
                "one item named twice is refused rather than merged");
    }

    @Test
    void aTradeListsWhatTheResidentSellsAndBuysWhenItsOwnerKeepsPrices() {
        Offer everything = offer(EnumSet.allOf(Kind.class), Map.of(), List.of("home"));
        List<ResidentActionPort.Terms> sells = new java.util.ArrayList<>(List.of(
                new ResidentActionPort.Terms("minecraft:bread", 3, 1, 2)));
        for (int index = 0; index < ActionMenu.MAX_SELLS + 2; index++) {
            sells.add(new ResidentActionPort.Terms("minecraft:wheat_seeds", 32, 1, 8));
        }
        ResidentActionPort.Prices prices = new ResidentActionPort.Prices("minecraft:emerald", 4, sells,
                List.of(new ResidentActionPort.Terms("minecraft:oak_log", 8, 1, 2)));

        JsonObject trade = new ActionMenu(everything, SENSES, Optional.empty(), Optional.empty(), Optional.of(prices))
                .context().getAsJsonObject("goods_prices").getAsJsonObject("trade");

        assertFalse(trade.has("how"), "a quoted price cannot instruct anyone to submit a chat trade");
        assertEquals("emerald", trade.get("prices_counted_in").getAsString());
        assertEquals("{\"thing\":\"bread\",\"count\":3,\"price\":1,\"you_can_spare\":2}",
                trade.getAsJsonArray("what_you_offer").get(0).toString());
        assertEquals(ActionMenu.MAX_SELLS, trade.getAsJsonArray("what_you_offer").size(), "a long list is cut, not the prompt");
        assertEquals("[{\"thing\":\"oak log\",\"count\":8,\"price\":1,\"you_still_want\":2}]",
                trade.getAsJsonArray("what_you_seek").toString());
        assertEquals(4, trade.get("you_carry_to_pay_with").getAsInt());
        assertFalse(trade.toString().contains("minecraft:"));

        assertFalse(menu(everything, SENSES, Optional.empty(), Optional.empty()).context().has("goods_prices"),
                "an owner without prices supplies nothing to discuss");
        assertFalse(new ActionMenu(everything, SENSES, Optional.empty(), Optional.empty(), Optional.of(
                new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(), List.of()))).context()
                .has("goods_prices"), "an empty price list supplies nothing to discuss");
        assertFalse(new ActionMenu(everything, new ActionSenses(Map.of(), List.of()), Optional.empty(), Optional.empty(),
                Optional.of(prices)).context().getAsJsonObject("you_can_do").has("trade"),
                "a resident that carries nothing still cannot trade, prices or no");
    }

    @Test
    void aGiftListsOnlyWhatTheResidentCanSpareWhenItsOwnerKeepsPrices() {
        Offer everything = offer(EnumSet.allOf(Kind.class), Map.of(), List.of("home"));
        ResidentActionPort.Prices spares = new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(
                new ResidentActionPort.Terms("minecraft:bread", 3, 1, 2),
                new ResidentActionPort.Terms("minecraft:wheat_seeds", 32, 1, 0)), List.of());

        JsonObject give = new ActionMenu(everything, SENSES, Optional.empty(), Optional.empty(), Optional.of(spares))
                .context().getAsJsonObject("you_can_do").getAsJsonObject("give");
        assertTrue(give.get("how").getAsString().startsWith("hand them things you can spare"));
        assertEquals("[{\"thing\":\"bread\",\"you_can_spare\":2}]", give.getAsJsonArray("you_can_spare").toString(),
                "what it cannot spare is not offered, though it carries six loaves");

        JsonObject none = new ActionMenu(everything, SENSES, Optional.empty(), Optional.empty(), Optional.of(
                new ResidentActionPort.Prices("minecraft:emerald", 0, List.of(), List.of()))).context();
        assertFalse(none.getAsJsonObject("you_can_do").has("give"));
        assertEquals("you have nothing to spare beyond what you need for work and food",
                none.getAsJsonObject("you_cannot_do_now").get("give").getAsString());

        assertEquals("hand them things you carry, listed in gives", menu(everything, SENSES, Optional.empty(),
                Optional.empty()).context().getAsJsonObject("you_can_do").get("give").getAsString(),
                "an owner without prices leaves the gift as it was, to judge at hand-over");
    }

    @Test
    void codesReadAsPlainWords() {
        assertEquals("needing that for work or food", ActionMenu.why("item_needed"));
        assertEquals("that is under its price", ActionMenu.why("price_too_low"));
        assertEquals("it is the last guard on watch, and someone has to keep the watch",
                ActionMenu.why("last_guard_on_watch"));
        assertEquals("the player does not have it to give", ActionMenu.why("player_lacks_items"));
        assertEquals("the ground there changed before it could be done", ActionMenu.why("place_cell_changed"));
        assertEquals("it is starving and will not part with food", ActionMenu.why("starving_keeps_food"));
        assertEquals("someone in its village is starving, so the village is keeping its food",
                ActionMenu.why("village_starving_keeps_food"));
        assertEquals("the ground there changed before it could be done", ActionMenu.why("plant_place_changed"));
        assertEquals("it cannot put a price on things just now", ActionMenu.why("economy_unavailable"));
        assertEquals("no way through", ActionMenu.why("navigation_failed_no_route"));
        assertEquals("no way through", ActionMenu.why("navigation_stalled"));
        assertEquals("exchange failed inventory full", ActionMenu.why("exchange_failed_inventory_full"),
                "a code this build does not know reads as its own words");
        assertEquals("walking to the village bell", ActionMenu.doing(Kind.GO_TO, Optional.of("the village bell")));
        assertEquals("showing them the way to Ada", ActionMenu.doing(Kind.LEAD, Optional.of("Ada")));
        assertEquals("they stopped following and were left behind", ActionMenu.why("player_left_behind"));
    }

    private static ActionMenu menu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone) {
        return new ActionMenu(offer, senses, doing, lastDone);
    }

    private static Offer offer(EnumSet<Kind> available, Map<Kind, String> unavailable, List<String> places) {
        return new Offer(available, unavailable, places, Optional.empty());
    }

    private static Map<String, Integer> carried() {
        Map<String, Integer> carried = new LinkedHashMap<>();
        carried.put("minecraft:bread", 6);
        carried.put("minecraft:wheat_seeds", 12);
        return carried;
    }

    private static ProposedAction proposal(String action, String place, String target) {
        return new ProposedAction(action, place, target, List.of(), List.of());
    }

    private static Resolution.Request request(Resolution resolution) {
        return assertInstanceOf(Resolution.Request.class, resolution);
    }

    private static String refusal(Resolution resolution) {
        return assertInstanceOf(Resolution.Refused.class, resolution).reason();
    }
}
