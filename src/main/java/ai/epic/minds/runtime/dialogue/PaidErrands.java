package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ActionMenu.Resolution;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.CraftOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.CraftTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The paid errands on one turn's {@link ActionMenu}: a sale from the village's store
 * ({@code sell_from_store}, Villagers API 3.4), an order to a crafter ({@code craft_to_order}, 3.5)
 * and a hire as a guard or a porter ({@code hire}, 3.6). Each has the behavior owner's own offer
 * and prices, read for the turn by {@link ConversationActions#menu}; this owner words each as a
 * menu entry, or the owner's reason it is not on offer, and judges what a reply proposes against
 * it, so a sale must have the entire requested quantity available from the store, an order only what the crafter makes and at
 * most {@link #MAX_ORDER}, and a hire only a work on offer, whole minutes within the longest on
 * offer, and pay, with goods to carry for a porter alone. A planting ({@code plant}, 3.7) is of one
 * sapling or seed, the player's own or one the village supplies, planted where the player is looking. A
 * placing ({@code place_blocks}, 3.9) is of the player's own blocks alone, one kind and at most
 * {@link #MOST_PLACED}, asked for nothing more: the one errand here that is never paid, kept with
 * the others since it shares their quote before consent. Prices stay the owner's: whether a
 * proposal keeps to them is judged by its quote before the player is asked. Pure and immutable.
 */
final class PaidErrands {
    /** Most of one thing a crafter makes in one order: a stack. */
    static final int MAX_ORDER = 64;
    /** Most blocks placed in one placing, Villagers' {@code VillagerRequestAction.MAX_PLACED}. */
    static final int MOST_PLACED = 8;

    private final Optional<Prices> store;
    private final Optional<CraftOffer> craft;
    private final Optional<HireOffer> hire;

    PaidErrands(Optional<Prices> store, Optional<CraftOffer> craft, Optional<HireOffer> hire) {
        this.store = Objects.requireNonNull(store, "store");
        this.craft = Objects.requireNonNull(craft, "craft");
        this.hire = Objects.requireNonNull(hire, "hire");
    }

    /** What the village's store spares through the resident this turn, at the owner's prices. */
    Optional<Prices> store() {
        return store;
    }

    /** What the resident makes to order this turn, at the owner's prices. */
    Optional<CraftOffer> craft() {
        return craft;
    }

    /** What the resident may be hired for this turn, at the owner's wages. */
    Optional<HireOffer> hire() {
        return hire;
    }

    /** Adds the entry for one paid errand the behavior owner offers this turn. */
    void entry(Kind kind, JsonObject can, JsonObject cannot) {
        switch (kind) {
            case CRAFT_TO_ORDER -> toOrder(can, cannot, kind);
            case HIRE -> forHire(can, cannot, kind);
            case PLANT -> toPlant(can, kind);
            case PLACE_BLOCKS -> can.addProperty(kind.word(), "place up to " + MOST_PLACED + " of one kind of "
                    + "their own building blocks, or one torch or lantern, for them: the first on the block they "
                    + "are looking at and the rest in a line the way they face (asks: those blocks, which they hand "
                    + "you; it costs them nothing more); the player approves the exact offer with [Agree]");
            default -> throw new IllegalArgumentException(kind + " is no paid errand.");
        }
    }

    /** Judges a proposal for one paid errand. */
    Resolution resolve(Kind kind, ProposedAction proposed) {
        return switch (kind) {
            case SELL_FROM_STORE -> fromStore(proposed.gives(), proposed.asks());
            case CRAFT_TO_ORDER -> toOrder(proposed.gives(), proposed.asks());
            case HIRE -> hired(proposed);
            case PLANT -> planted(proposed);
            case PLACE_BLOCKS -> placed(proposed.asks());
            default -> throw new IllegalArgumentException(kind + " is no paid errand.");
        };
    }

    /**
     * The planting entry: one sapling or seed planted where the player is looking, theirs for
     * nothing or the store's at its price, with what the store has to plant.
     */
    private void toPlant(JsonObject can, Kind kind) {
        JsonObject entry = new JsonObject();
        entry.addProperty("how", "plant one sapling or seed for them on the ground they are looking at, near them "
                + "(gives: the one thing); asks: that very thing if they hand you their own, and then it is free, or "
                + "else the price, for one the village supplies; the player approves the exact offer with [Agree]");
        List<Terms> plants = store.stream().flatMap(list -> list.sells().stream())
                .filter(terms -> terms.available() > 0 && plantable(terms.itemKey())).toList();
        if (!plants.isEmpty()) {
            entry.addProperty("prices_counted_in", ActionMenu.words(store.orElseThrow().currencyKey()));
            entry.add("shared_plants_available", ActionMenu.terms(plants, ActionMenu.MAX_SELLS, "village_can_spare"));
        }
        can.add(kind.word(), entry);
    }

    /** Whether an item is one a resident plants: a sapling, or a crop's seed. */
    static boolean plantable(String itemKey) {
        String path = itemKey.substring(itemKey.indexOf(':') + 1);
        return path.endsWith("_sapling") || path.endsWith("_seeds") || path.equals("carrot") || path.equals("potato");
    }

    /** A planting: one plantable thing, paid for with that very thing (the player's own) or a price. */
    private Resolution planted(ProposedAction proposed) {
        if (proposed.gives().size() != 1) {
            return new Resolution.Refused("a planting is of one sapling or seed");
        }
        Optional<List<Stack>> named = ActionMenu.asked(proposed.gives());
        if (named.isEmpty() || !plantable(named.orElseThrow().getFirst().itemKey())) {
            return new Resolution.Refused("that is not something to plant");
        }
        Stack plant = new Stack(named.orElseThrow().getFirst().itemKey(), 1);
        Resolution priced = paid(proposed.asks());
        if (!(priced instanceof Resolution.Request paid)) {
            return priced;
        }
        return ActionMenu.request(Kind.PLANT, Optional.empty(), Optional.empty(), List.of(plant), paid.playerGives());
    }

    /**
     * A placing: one kind of the player's own blocks, at most {@link #MOST_PLACED}, asked for nothing
     * more. Which blocks may be placed, and where, is the owner's, judged by its quote.
     */
    private static Resolution placed(List<ProposedAction.Item> asks) {
        Optional<List<Stack>> named = ActionMenu.asked(asks);
        if (named.isEmpty() || named.orElseThrow().size() != 1) {
            return new Resolution.Refused("a placing is of one kind of their blocks");
        }
        Stack blocks = blockForm(named.orElseThrow().getFirst());
        if (blocks.count() > MOST_PLACED) {
            return new Resolution.Refused("it places at most " + MOST_PLACED + " blocks at a time");
        }
        return ActionMenu.request(Kind.PLACE_BLOCKS, Optional.empty(), Optional.empty(), List.of(), List.of(blocks));
    }

    /**
     * The block a name for blocks means: a reply naming "brick" or "oak plank" means the block
     * ({@code minecraft:bricks}, {@code minecraft:oak_planks}), not the item of the same root, which
     * is never placed. On the test server at 02:39 on 2026-11-15 three bricks named "brick" were quoted as the
     * clay item and refused {@code not_placeable}. Which blocks may be placed stays Villagers'.
     */
    static Stack blockForm(Stack named) {
        String key = named.itemKey();
        String path = key.substring(key.indexOf(':') + 1);
        boolean singular = path.equals("brick") || path.endsWith("_brick") || path.equals("plank")
                || path.endsWith("_plank");
        return singular ? new Stack(key + "s", named.count()) : named;
    }

    /** What the player hands over, as a request with nothing else; a refusal when it names nothing. */
    private static Resolution paid(List<ProposedAction.Item> asks) {
        Optional<List<Stack>> named = ActionMenu.asked(asks);
        if (named.isEmpty()) {
            return new Resolution.Refused("it could not name what it wanted");
        }
        if (named.orElseThrow().isEmpty()) {
            return new Resolution.Refused("it did not say which items");
        }
        return new Resolution.Request(Kind.TAKE, Optional.empty(), Optional.empty(), List.of(), named.orElseThrow());
    }

    /** Reads only positive store lots for discussion; the merchant owns any eventual sale. */
    Optional<JsonObject> storePrices() {
        return store.filter(list -> list.sells().stream().anyMatch(line -> line.available() > 0)).map(spare -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("prices_counted_in", ActionMenu.words(spare.currencyKey()));
            entry.add("available_from_shared_supplies", ActionMenu.terms(spare.sells().stream().filter(line -> line.available() > 0)
                    .toList(), ActionMenu.MAX_SELLS, "village_can_spare"));
            return entry;
        });
    }

    /**
     * The order entry: what the resident makes to order, each with its price for one lot, how many
     * lots the spare materials cover, the materials one lot takes (a player who brings some pays
     * less) and about how long it takes; or why it makes nothing now.
     */
    private void toOrder(JsonObject can, JsonObject cannot, Kind kind) {
        Optional<CraftOffer> making = craft.filter(offer -> offer.unavailable().isEmpty() && !offer.makes().isEmpty());
        if (making.isEmpty()) {
            cannot.addProperty(kind.word(), craft.flatMap(CraftOffer::unavailable).map(ActionMenu::why)
                    .orElse("you make nothing to order now"));
            return;
        }
        JsonArray makes = new JsonArray();
        // What it has the materials for comes first, so it is named first and is never cut off by the limit.
        making.orElseThrow().makes().stream()
                .sorted(java.util.Comparator.comparing((CraftTerms terms) -> terms.available() == 0))
                .limit(ActionMenu.MAX_SELLS).forEach(terms -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("thing", ActionMenu.words(terms.itemKey()));
            entry.addProperty("count", terms.items());
            entry.addProperty("price", terms.currency());
            entry.addProperty("lots_you_have_materials_for", terms.available());
            entry.addProperty("materials_for_one_lot", terms.bill().stream()
                    .map(line -> line.count() + " " + ActionMenu.words(line.itemKey())).collect(Collectors.joining(", ")));
            entry.addProperty("about_minutes", Math.max(1, Math.round(terms.estimatedTicks() / 1200.0)));
            makes.add(entry);
        });
        JsonObject entry = new JsonObject();
        entry.addProperty("how", "make one kind of thing to their order (gives: the thing and how many) and trade it "
                + "to them for what they hand you (asks: the price, and any of the materials they bring, which lower "
                + "it); the player approves the exact offer with [Agree]");
        entry.addProperty("prices_counted_in", ActionMenu.words(making.orElseThrow().currencyKey()));
        entry.add("you_make", makes);
        can.add(kind.word(), entry);
    }

    /**
     * The hire entry: each work the resident may be hired for, with its wage, and the longest hire on
     * offer; each work it may not be hired for, with the owner's reason; or why it is not for hire.
     */
    private void forHire(JsonObject can, JsonObject cannot, Kind kind) {
        Optional<HireOffer> hiring = hire.filter(offer -> !offer.works().isEmpty() && offer.maxMinutes() > 0);
        if (hiring.isEmpty()) {
            cannot.addProperty(kind.word(), hire.flatMap(offer -> offer.unavailable().values().stream().findFirst())
                    .map(ActionMenu::why).orElse("you are not for hire now"));
            return;
        }
        HireOffer offer = hiring.orElseThrow();
        JsonArray works = new JsonArray();
        for (HireTerms terms : offer.works()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("work", terms.work());
            entry.addProperty("wage", terms.minutes() + (terms.minutes() == 1 ? " minute" : " minutes") + " for "
                    + terms.currency() + " " + ActionMenu.words(offer.currencyKey()));
            works.add(entry);
        }
        JsonObject entry = new JsonObject();
        entry.addProperty("how", "be hired for some minutes, proposed as soon as they ask: place is the work, target "
                + "the minutes, and asks both the wage listed here and, for a porter, every load they will hand you to "
                + "carry; the game shows the exact offer; they choose [Agree] before you start");
        entry.add("works", works);
        entry.addProperty("longest_minutes", offer.maxMinutes());
        if (!offer.unavailable().isEmpty()) {
            JsonObject not = new JsonObject();
            offer.unavailable().forEach((work, code) -> not.addProperty(work, ActionMenu.why(code)));
            entry.add("not_for", not);
        }
        can.add(kind.word(), entry);
    }

    /** A sale from the store: its goods named from what the store spares, the price from the player. */
    private Resolution fromStore(List<ProposedAction.Item> gives, List<ProposedAction.Item> asks) {
        List<Stack> storeGives = new ArrayList<>();
        for (ProposedAction.Item line : gives) {
            Optional<Terms> spared = store.stream().flatMap(list -> list.sells().stream())
                    .filter(terms -> terms.available() > 0 && (ActionMenu.words(terms.itemKey()).equalsIgnoreCase(line.item())
                            || terms.itemKey().equalsIgnoreCase(line.item()))).findFirst();
            if (spared.isEmpty()) {
                return new Resolution.Refused("the village has no " + line.item() + " to spare");
            }
            Terms terms = spared.orElseThrow();
            if (line.count() > terms.available()) {
                return new Resolution.Refused("the village cannot spare that many " + line.item());
            }
            storeGives.add(new Stack(terms.itemKey(), line.count()));
        }
        Resolution priced = paid(asks);
        if (!(priced instanceof Resolution.Request paid)) {
            return priced;
        }
        if (storeGives.isEmpty() || ActionMenu.distinct(storeGives) != storeGives.size()) {
            return new Resolution.Refused("it did not say which items");
        }
        return ActionMenu.request(Kind.SELL_FROM_STORE, Optional.empty(), Optional.empty(), storeGives, paid.playerGives());
    }

    /** An order: one kind of thing the resident makes, at most a stack, the payment from the player. */
    private Resolution toOrder(List<ProposedAction.Item> gives, List<ProposedAction.Item> asks) {
        if (gives.size() != 1) {
            return new Resolution.Refused("an order is for one kind of thing");
        }
        ProposedAction.Item wanted = gives.getFirst();
        Optional<CraftTerms> made = craft.stream().flatMap(offer -> offer.makes().stream())
                .filter(terms -> ActionMenu.words(terms.itemKey()).equalsIgnoreCase(wanted.item())
                        || terms.itemKey().equalsIgnoreCase(wanted.item())).findFirst();
        if (made.isEmpty()) {
            return new Resolution.Refused("it does not make " + wanted.item() + " to order");
        }
        Resolution priced = paid(asks);
        if (!(priced instanceof Resolution.Request paid)) {
            return priced;
        }
        return ActionMenu.request(Kind.CRAFT_TO_ORDER, Optional.empty(), Optional.empty(),
                List.of(new Stack(made.orElseThrow().itemKey(), Math.min(wanted.count(), MAX_ORDER))), paid.playerGives());
    }

    /** A hire: a work on offer, whole minutes within the longest on offer, and pay; a porter's load besides. */
    private Resolution hired(ProposedAction proposed) {
        Optional<HireOffer> offered = hire.filter(offer -> offer.maxMinutes() > 0);
        Optional<HireTerms> work = offered.stream().flatMap(offer -> offer.works().stream())
                .filter(terms -> terms.work().equalsIgnoreCase(proposed.place())).findFirst();
        if (work.isEmpty()) {
            return new Resolution.Refused("it is not for hire as " + (proposed.place().isEmpty() ? "that"
                    : proposed.place()));
        }
        int minutes;
        try {
            minutes = Integer.parseInt(proposed.target().replaceAll("[^0-9]", ""));
        } catch (NumberFormatException none) {
            return new Resolution.Refused("it did not say for how many minutes");
        }
        if (minutes < 1 || minutes > offered.orElseThrow().maxMinutes()) {
            return new Resolution.Refused("it can be hired for at most " + offered.orElseThrow().maxMinutes()
                    + " minutes now");
        }
        Resolution priced = paid(proposed.asks());
        if (!(priced instanceof Resolution.Request paid)) {
            return priced;
        }
        String currency = offered.orElseThrow().currencyKey();
        if (paid.playerGives().stream().noneMatch(stack -> stack.itemKey().equals(currency))) {
            return new Resolution.Refused("it was not paid");
        }
        if (work.orElseThrow().work().equals("guard")
                && paid.playerGives().stream().anyMatch(stack -> !stack.itemKey().equals(currency))) {
            return new Resolution.Refused("a guard carries nothing");
        }
        return new Resolution.Request(Kind.HIRE, Optional.of(work.orElseThrow().work()), Optional.empty(), List.of(),
                paid.playerGives(), minutes);
    }
}
