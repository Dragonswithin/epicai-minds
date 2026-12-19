package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.CraftOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Offer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * One turn's menu of what a resident can do for the player: the words the model is shown, and the
 * judge of what its reply then proposes.
 *
 * <p>Built from the behavior owner's {@link Offer} and the body's {@link ActionSenses} at one
 * moment, a menu does two things. {@link #context} is the block added to the model's context: each
 * possible action under {@code you_can_do} with the places, targets or lists it takes, each
 * impossible one under {@code you_cannot_do_now} with the reason in plain words, and what the
 * resident is doing for the player or last did. {@link #resolve} turns a {@link ProposedAction}'s
 * words into a concrete request, or refuses it with a reason a player can read: an action that is
 * not offered, a place that was not listed, an item the resident does not carry, a mob it does not
 * see. A menu is built again after the reply, so a proposal is always judged against the present.
 * Read-only goods prices list what the behavior owner says the resident sells
 * and buys and for how much ({@link Prices}), so that it bargains from its own figures; whether a
 * proposed trade keeps to them is the owner's to judge, not this menu's. The same list says what
 * the resident can spare, beyond its role's keep and its food floor, so the entry for a gift lists
 * only that, and a resident with nothing to spare is told it cannot give: otherwise a model offers
 * the very food the owner then keeps back as needed. Without prices the gift entry is as it was,
 * what the resident carries, and the owner judges the hand-over alone. Goods trading requires the
 * native merchant window. Until available, the model may describe prices. The paid errands, a sale from
 * the village's store, an order and a hire, are worded and judged by {@link PaidErrands} from the
 * owner's own offers for them.
 *
 * <p>Item and mob names are the same lowercase words the model sees in its senses: the key's path
 * with underscores as spaces ({@code minecraft:wheat_seeds} is {@code wheat seeds}). A gift may be limited to what is carried. A trade must preserve its full proposed counts. What the player is asked to hand over cannot be checked here:
 * it becomes an item key by the same rule and the exchange itself proves it. This class is pure
 * and immutable; it submits nothing, and the behavior owner still judges every request.
 */
public final class ActionMenu {
    /** Most things a menu lists that the resident sells, and that it buys. */
    static final int MAX_SELLS = 6;
    static final int MAX_BUYS = 4;

    private final Offer offer;
    private final ActionSenses senses;
    private final Optional<String> doing;
    private final Optional<String> lastDone;
    private final Optional<Prices> prices;
    /** The paid errands on offer: a sale from the store, an order, a hire. */
    private final PaidErrands errands;

    /** A menu for a resident whose behavior owner keeps no prices. */
    public ActionMenu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone) {
        this(offer, senses, doing, lastDone, Optional.empty());
    }

    /**
     * @param doing what the resident is doing for this player now, as {@link #doing} words it
     * @param lastDone how the last thing it did for this player ended, in plain words
     * @param prices what the resident sells and buys now, when its behavior owner keeps prices
     */
    public ActionMenu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone,
                      Optional<Prices> prices) {
        this(offer, senses, doing, lastDone, prices, Optional.empty());
    }

    /**
     * @param store what the village's store spares through this resident now, at the behavior
     *     owner's prices, when it may sell from the store
     */
    public ActionMenu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone,
                      Optional<Prices> prices, Optional<Prices> store) {
        this(offer, senses, doing, lastDone, prices, store, Optional.empty());
    }

    /**
     * @param craft what the resident makes to order now, at the behavior owner's prices, when it
     *     may take an order
     */
    public ActionMenu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone,
                      Optional<Prices> prices, Optional<Prices> store, Optional<CraftOffer> craft) {
        this(offer, senses, doing, lastDone, prices, store, craft, Optional.empty());
    }

    /**
     * @param hire what the resident may be hired for now, at the behavior owner's wages, when it may be hired
     */
    public ActionMenu(Offer offer, ActionSenses senses, Optional<String> doing, Optional<String> lastDone,
                      Optional<Prices> prices, Optional<Prices> store, Optional<CraftOffer> craft,
                      Optional<HireOffer> hire) {
        this.errands = new PaidErrands(store, craft, hire);
        this.offer = Objects.requireNonNull(offer, "offer");
        this.senses = Objects.requireNonNull(senses, "senses");
        this.doing = Objects.requireNonNull(doing, "doing");
        this.lastDone = Objects.requireNonNull(lastDone, "lastDone");
        this.prices = Objects.requireNonNull(prices, "prices");
    }

    /** Only carried goods with actual owner prices can use this resident's merchant window. */
    boolean carriedMerchant() {
        return offer.carriedMerchant() && offer.available().contains(Kind.TRADE)
                && prices.filter(list -> !list.sells().isEmpty() || !list.buys().isEmpty()).isPresent();
    }

    /** Source-specific native authority and at least one complete spare village Store lot. */
    boolean storeMerchant() {
        return offer.storeMerchant() && offer.available().contains(Kind.SELL_FROM_STORE)
                && errands.store().stream().flatMap(list -> list.sells().stream())
                        .anyMatch(lot -> lot.available() >= lot.items());
    }

    /** The resident's own prices this turn, when its behavior owner keeps them. */
    Optional<Prices> trade() {
        return prices;
    }

    /**
     * The exact owner price authority used to compose a reply must still be current when it is
     * published. A missing read is not permission to use an earlier price. Compare only used
     * families, including unit, availability and currency, without comparing unrelated senses,
     * places or request progress. This does not set a price or judge an exchange.
     */
    static boolean samePrices(Optional<ActionMenu> captured, Optional<ActionMenu> current, Set<PriceFamily> used) {
        return used.stream().allMatch(family -> switch (family) {
            case TRADE -> captured.flatMap(ActionMenu::trade).equals(current.flatMap(ActionMenu::trade));
            case STORE -> captured.flatMap(menu -> menu.errands.store()).equals(current.flatMap(menu -> menu.errands.store()));
            case CRAFT -> captured.flatMap(menu -> menu.errands.craft()).equals(current.flatMap(menu -> menu.errands.craft()));
            case HIRE -> captured.flatMap(menu -> menu.errands.hire()).equals(current.flatMap(menu -> menu.errands.hire()));
        });
    }

    enum PriceFamily { TRADE, STORE, CRAFT, HIRE }

    /** The paid errands on offer this turn, with their owner's prices and wages. */
    PaidErrands errands() {
        return errands;
    }

    /** Whether the behavior owner currently permits a gift of the resident's own spare stock. */
    boolean gives() {
        return offer.available().contains(Kind.GIVE);
    }

    /** Whether the resident may accept things from the player this turn, which is how it is paid for talk. */
    boolean takes() {
        return offer.available().contains(Kind.TAKE);
    }

    /**
     * What this menu offers and withholds, for an operator line and with no word of the turn in it:
     * {@code offered=<kinds> withheld=<kind:code,...> places=<label|label|...>}, kinds by their reply
     * words in a fixed order, place labels with spaces as underscores.
     */
    String summary() {
        StringBuilder offered = new StringBuilder();
        StringBuilder withheld = new StringBuilder();
        for (Kind kind : Kind.values()) {
            if (offer.available().contains(kind)) {
                offered.append(offered.isEmpty() ? "" : ",").append(kind.word());
            } else {
                withheld.append(withheld.isEmpty() ? "" : ",").append(kind.word()).append(':')
                        .append(Objects.requireNonNullElse(offer.unavailable().get(kind), "unavailable"));
            }
        }
        return "offered=" + (offered.isEmpty() ? "none" : offered) + " withheld="
                + (withheld.isEmpty() ? "none" : withheld) + " places=" + (offer.places().isEmpty() ? "none"
                : String.join("|", offer.places()).replace(' ', '_'));
    }

    /** How many of an item the resident carries this turn; none when it carries no such thing. */
    int carries(String itemKey) {
        return Math.max(0, senses.carried().getOrDefault(itemKey, 0));
    }

    /**
     * How many of each thing this turn's context says the resident can part with, in the words it
     * names them by: what its price list says it can spare, and for anything else what it carries.
     * A promise of more than this is not kept ({@link Dealings#accepted}).
     */
    Map<String, Integer> counts() {
        Map<String, Integer> counts = new HashMap<>();
        senses.carried().forEach((key, count) -> counts.merge(words(key), Math.max(0, count), Integer::sum));
        prices.ifPresent(list -> list.sells().forEach(line -> counts.put(words(line.itemKey()),
                Math.max(0, line.available()))));
        return Map.copyOf(counts);
    }

    /** What a proposal comes to. */
    public sealed interface Resolution {
        /** End what the resident is doing for the player. */
        record Stop() implements Resolution {
        }

        /** A request ready to submit, once the ids of the conversation are added. */
        record Request(Kind kind, Optional<String> place, Optional<UUID> target, List<Stack> residentGives,
                       List<Stack> playerGives, int minutes) implements Resolution {
            /** A request that is not a hire. */
            public Request(Kind kind, Optional<String> place, Optional<UUID> target, List<Stack> residentGives,
                           List<Stack> playerGives) {
                this(kind, place, target, residentGives, playerGives, 0);
            }
        }

        /** Nothing to submit; {@code reason} completes "could not do that: ...". */
        record Refused(String reason) implements Resolution {
        }
    }

    /** The context entries that tell the model what it can do this turn. */
    public JsonObject context() {
        JsonObject can = new JsonObject();
        JsonObject cannot = new JsonObject();
        JsonObject goodsPrices = new JsonObject();
        for (Kind kind : Kind.values()) {
            String refusal = offer.unavailable().get(kind);
            if (!offer.available().contains(kind)) {
                cannot.addProperty(kind.word(), why(refusal == null ? "unavailable" : refusal));
                continue;
            }
            switch (kind) {
                case FOLLOW -> can.addProperty(kind.word(), "walk along with them until they say stop or goodbye");
                case STAY -> can.addProperty(kind.word(), "wait where you stand for a few minutes");
                case COME_HERE -> can.addProperty(kind.word(), "walk over to them");
                // Said apart, or a model leads a player who asked it to go somewhere by itself (2026-11-15).
                case GO_TO -> described(listed(can, cannot, kind, "place", offer.places(), "you know no place to go"),
                        "go there by yourself; they do not come with you, and may meet you there");
                case LEAD -> described(listed(can, cannot, kind, "place", offer.places(),
                        "you know no place to take them to"),
                        "show them the way: you walk there and they follow you, and you wait if they fall behind");
                case GIVE -> giving(can, cannot, kind);
                case TAKE -> can.addProperty(kind.word(), "ask for a gift in the same reply that names what you want: take, exact share in asks. Only [Agree] approves; thank them for offering until delivery is confirmed");
                case TRADE -> {
                    if (carriedMerchant()) {
                        can.addProperty(kind.word(), "offer one priced recipe from goods_prices.trade, the goods you carry yourself, using gives and asks; "
                                + "only taking the native result accepts it");
                    } else {
                        cannot.addProperty(kind.word(), "goods trades require the merchant window, currently unavailable");
                    }
                    prices.filter(list -> !list.sells().isEmpty() || !list.buys().isEmpty())
                            .ifPresent(list -> goodsPrices.add(kind.word(), priced(list)));
                }
                case SELL_FROM_STORE -> {
                    if (storeMerchant()) {
                        can.addProperty(kind.word(), "offer one priced lot of the village's shared supplies from goods_prices.sell_from_store, using gives and asks; "
                                + "you may trade these as well as what you carry, so when they ask for an amount listed there, "
                                + "or for more than you carry, offer that lot rather than a smaller amount of your own; "
                                + "only taking the native result accepts it");
                    } else {
                        cannot.addProperty(kind.word(), "shared supplies require the merchant window, currently unavailable");
                    }
                    errands.storePrices().ifPresent(list -> goodsPrices.add(kind.word(), list));
                }
                case FIGHT -> listed(can, cannot, kind, "target", senses.hostiles().stream()
                        .map(hostile -> words(hostile.typeKey())).distinct().toList(), "you see nothing hostile");
                case DEFEND -> can.addProperty(kind.word(), "stay beside them and fight off hostile mobs for a few minutes");
                case CRAFT_TO_ORDER, HIRE, PLANT, PLACE_BLOCKS -> errands.entry(kind, can, cannot);
            }
        }
        doing.ifPresent(task -> can.addProperty(ProposedAction.STOP, "stop " + task));
        JsonObject context = new JsonObject();
        context.add("you_can_do", can);
        if (!goodsPrices.isEmpty()) {
            context.add("goods_prices", goodsPrices);
        }
        if (cannot.size() > 0) {
            context.add("you_cannot_do_now", cannot);
        }
        doing.ifPresent(task -> {
            JsonObject request = new JsonObject();
            request.addProperty("intent", task);
            request.addProperty("meaning", "owner request in progress; not proof of native movement, a clear route or arrival");
            context.add("owner_request_in_progress", request);
        });
        lastDone.ifPresent(outcome -> context.addProperty("last_thing_you_did_for_them", outcome));
        return context;
    }

    /**
     * The trade entry with the resident's prices: each line is so many of a thing for so much of
     * the currency, what it sells first and what it buys after, and what it carries to pay with.
     */
    private static JsonObject priced(Prices list) {
        JsonObject trade = new JsonObject();
        trade.addProperty("prices_counted_in", words(list.currencyKey()));
        trade.add("what_you_offer", terms(list.sells(), MAX_SELLS, "you_can_spare"));
        trade.add("what_you_seek", terms(list.buys(), MAX_BUYS, "you_still_want"));
        trade.addProperty("you_carry_to_pay_with", list.currencyCarried());
        return trade;
    }

    static JsonArray terms(List<Terms> lines, int most, String availableAs) {
        JsonArray listed = new JsonArray();
        lines.stream().limit(most).forEach(line -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("thing", words(line.itemKey()));
            entry.addProperty("count", line.items());
            entry.addProperty("price", line.currency());
            entry.addProperty(availableAs, line.available());
            listed.add(entry);
        });
        return listed;
    }

    /**
     * The gift entry: what the resident can spare, by its owner's price list, when the owner keeps
     * one; otherwise what it carries.
     */
    private void giving(JsonObject can, JsonObject cannot, Kind kind) {
        if (senses.carried().isEmpty() || prices.isEmpty()) {
            carrying(can, cannot, kind, "hand them things you carry, listed in gives");
            return;
        }
        JsonArray spare = new JsonArray();
        prices.orElseThrow().sells().stream().filter(line -> line.available() > 0).limit(MAX_SELLS).forEach(line -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("thing", words(line.itemKey()));
            entry.addProperty("you_can_spare", line.available());
            spare.add(entry);
        });
        if (spare.isEmpty()) {
            cannot.addProperty(kind.word(), "you have nothing to spare beyond what you need for work and food");
            return;
        }
        JsonObject give = new JsonObject();
        give.addProperty("how", "hand them things you can spare, listed in gives; what you need for work and food "
                + "you keep");
        give.add("you_can_spare", spare);
        can.add(kind.word(), give);
    }

    private void carrying(JsonObject can, JsonObject cannot, Kind kind, String how) {
        if (senses.carried().isEmpty()) {
            cannot.addProperty(kind.word(), "you carry nothing");
        } else {
            can.addProperty(kind.word(), how);
        }
    }

    /** Lists an action's choices, or says it cannot be done for want of any; the entry, when there is one. */
    private static Optional<JsonObject> listed(JsonObject can, JsonObject cannot, Kind kind, String field,
                                               List<String> choices, String whenNone) {
        if (choices.isEmpty()) {
            cannot.addProperty(kind.word(), whenNone);
            return Optional.empty();
        }
        JsonArray list = new JsonArray();
        choices.forEach(list::add);
        JsonObject entry = new JsonObject();
        entry.add(field, list);
        can.add(kind.word(), entry);
        return Optional.of(entry);
    }

    /** Adds what an action does to its entry. */
    private static void described(Optional<JsonObject> entry, String how) {
        entry.ifPresent(listing -> listing.addProperty("how", how));
    }

    /** Judges a proposal against this menu. */
    public Resolution resolve(ProposedAction proposed) {
        Objects.requireNonNull(proposed, "proposed");
        if (proposed.action().equals(ProposedAction.STOP)) {
            return doing.isPresent() ? new Resolution.Stop() : new Resolution.Refused("there was nothing to stop");
        }
        Optional<Kind> named = java.util.Arrays.stream(Kind.values())
                .filter(candidate -> candidate.word().equals(proposed.action())).findFirst();
        if (named.isEmpty()) {
            return new Resolution.Refused("that is not something a resident does");
        }
        Kind kind = named.orElseThrow();
        if (!offer.available().contains(kind)) {
            return new Resolution.Refused(why(offer.unavailable().getOrDefault(kind, "unavailable")));
        }
        return switch (kind) {
            case FOLLOW, STAY, COME_HERE, DEFEND -> request(kind, Optional.empty(), Optional.empty(), List.of(), List.of());
            case GO_TO, LEAD -> offer.places().stream().filter(label -> label.equalsIgnoreCase(proposed.place())).findFirst()
                    .<Resolution>map(label -> request(kind, Optional.of(label), Optional.empty(), List.of(), List.of()))
                    .orElseGet(() -> new Resolution.Refused("it knows no such place"));
            case FIGHT -> senses.hostiles().stream()
                    .filter(hostile -> proposed.target().isEmpty() || words(hostile.typeKey()).equalsIgnoreCase(proposed.target()))
                    .findFirst()
                    .<Resolution>map(hostile -> request(kind, Optional.empty(), Optional.of(hostile.entityId()), List.of(), List.of()))
                    .orElseGet(() -> new Resolution.Refused("it sees nothing like that to fight"));
            case GIVE -> exchange(kind, proposed.gives(), List.of(), true, false);
            case TAKE -> exchange(kind, List.of(), proposed.asks(), false, true);
            case TRADE -> exchange(kind, proposed.gives(), proposed.asks(), true, true);
            case SELL_FROM_STORE, CRAFT_TO_ORDER, HIRE, PLANT, PLACE_BLOCKS -> errands.resolve(kind, proposed);
        };
    }

    /**
     * What the player is asked to hand over, as item keys by the rule of the menu's words; a
     * refusal when a name is no item or a line is repeated. Empty asks resolve to an empty list.
     */
    static Optional<List<Stack>> asked(List<ProposedAction.Item> asks) {
        List<Stack> playerGives = new ArrayList<>();
        for (ProposedAction.Item line : asks) {
            String key = line.item().toLowerCase(Locale.ROOT).replace(' ', '_');
            try {
                playerGives.add(new Stack(key.contains(":") ? key : "minecraft:" + key, line.count()));
            } catch (IllegalArgumentException unknown) {
                return Optional.empty();
            }
        }
        return distinct(playerGives) == playerGives.size() ? Optional.of(List.copyOf(playerGives)) : Optional.empty();
    }

    private Resolution exchange(Kind kind, List<ProposedAction.Item> gives, List<ProposedAction.Item> asks,
                                boolean needsGives, boolean needsAsks) {
        List<Stack> residentGives = new ArrayList<>();
        for (ProposedAction.Item line : gives) {
            Optional<Map.Entry<String, Integer>> carried = senses.carried().entrySet().stream()
                    .filter(entry -> words(entry.getKey()).equalsIgnoreCase(line.item())
                            || entry.getKey().equalsIgnoreCase(line.item())).findFirst();
            if (carried.isEmpty()) {
                return new Resolution.Refused("it carries no " + line.item());
            }
            int available = carried.orElseThrow().getValue();
            if (kind == Kind.TRADE && line.count() > available) {
                return new Resolution.Refused("it no longer carries the whole proposed trade");
            }
            residentGives.add(new Stack(carried.orElseThrow().getKey(), Math.min(line.count(), available)));
        }
        List<Stack> playerGives = new ArrayList<>();
        for (ProposedAction.Item line : asks) {
            String key = line.item().toLowerCase(Locale.ROOT).replace(' ', '_');
            try {
                playerGives.add(new Stack(key.contains(":") ? key : "minecraft:" + key, line.count()));
            } catch (IllegalArgumentException unknown) {
                return new Resolution.Refused("it could not name what it wanted");
            }
        }
        if ((needsGives && residentGives.isEmpty()) || (needsAsks && playerGives.isEmpty())
                || distinct(residentGives) != residentGives.size() || distinct(playerGives) != playerGives.size()) {
            return new Resolution.Refused("it did not say which items");
        }
        return request(kind, Optional.empty(), Optional.empty(), residentGives, playerGives);
    }

    static long distinct(List<Stack> stacks) {
        return stacks.stream().map(Stack::itemKey).distinct().count();
    }

    static Resolution request(Kind kind, Optional<String> place, Optional<UUID> target, List<Stack> residentGives,
                                      List<Stack> playerGives) {
        return new Resolution.Request(kind, place, target, List.copyOf(residentGives), List.copyOf(playerGives));
    }

    /** What a resident carrying out a request is doing, as the model and a notice word it. */
    public static String doing(Kind kind, Optional<String> place) {
        return switch (kind) {
            case FOLLOW -> "following them";
            case STAY -> "waiting here for them";
            case COME_HERE -> "walking over to them";
            case GO_TO -> "walking to " + place.orElse("a place");
            case LEAD -> "showing them the way to " + place.orElse("a place");
            case GIVE -> "handing them items";
            case TAKE -> "taking items they offered";
            case TRADE -> "trading items with them";
            case FIGHT -> "fighting a hostile mob";
            case DEFEND -> "guarding them";
            case SELL_FROM_STORE -> "getting them things the village can spare";
            case CRAFT_TO_ORDER -> "making something to their order";
            case HIRE -> "porter".equals(place.orElse("")) ? "carrying for them, hired" : "guarding them, hired";
            case PLANT -> "planting something for them";
            case PLACE_BLOCKS -> "placing their blocks for them";
        };
    }

    /** A behavior owner's refusal or outcome code in plain words; an unknown code reads as its own words. */
    public static String why(String code) {
        return switch (code) {
            case "kind_disabled" -> "residents here are not allowed to";
            case "asleep" -> "asleep";
            case "resting" -> "done for the day";
            case "on_duty", "called_to_duty" -> "on guard duty";
            case "fleeing", "escaping_harm" -> "getting away from danger";
            case "fighting" -> "in a fight";
            case "village_alarmed" -> "the village is under attack";
            case "resident_engaged", "resident_requested", "resident_busy", "request_committing" -> "busy with something else";
            case "player_too_far", "player_lost", "player_not_online" -> "too far apart";
            case "item_not_carried" -> "not carrying that";
            case "item_needed" -> "needing that for work or food";
            // Villagers refuses a take, or the player's side of a trade, the player cannot pay.
            case "player_lacks_items" -> "the player does not have it to give";
            case "price_too_low" -> "that is under its price";
            // Villagers refuses a priced trade while EpicAI-Core's economy cannot be read.
            case "economy_unavailable" -> "it cannot put a price on things just now";
            case "target_not_visible" -> "nothing like that in sight";
            case "place_unknown" -> "no such place";
            case "place_out_of_reach" -> "too far up or down from the village";
            case "player_left_behind" -> "they stopped following and were left behind";
            case "navigation_stalled", "navigation_failed_no_route" -> "no way through";
            case "day_over" -> "the day's work was over";
            case "consent_missing", "consent_mismatch", "consent_expired" -> "the player had not agreed";
            case "expired" -> "enough time had passed";
            case "cancelled", "superseded" -> "asked to stop";
            case "unavailable" -> "not possible right now";
            case "store_short" -> "the village cannot spare that much";
            case "store_empty", "store_none" -> "the village has nothing to spare";
            case "store_unread", "store_unavailable" -> "the village supplies are unavailable just now";
            case "store_out_of_reach" -> "the shared supplies are out of reach";
            case "not_a_crafter" -> "it is no crafter";
            case "not_made_here" -> "that is not made here";
            case "crafter_has_order" -> "already making something for the village";
            case "village_needs_first" -> "the village's own needs come first";
            case "no_table" -> "the village has no crafting table";
            case "materials_short" -> "short of the materials";
            case "craft_unavailable" -> "not taking orders just now";
            case "not_armed" -> "it carries no weapon";
            // Villagers API 3.13: the village's last guard on watch that nobody has hired stays on it.
            case "last_guard_on_watch" -> "it is the last guard on watch, and someone has to keep the watch";
            case "hire_unpriced" -> "no wage is set for it yet";
            case "hire_served" -> "the time it was hired for is up";
            case "hungry" -> "too hungry to go on";
            case "out_of_bounds" -> "too far from the village";
            case "work_unknown" -> "no such work";
            case "no_place" -> "no fit ground where they were looking";
            case "place_unsuitable" -> "the ground there will not take it";
            case "place_kept_clear" -> "that ground is kept clear";
            case "not_plantable" -> "that is not something to plant";
            case "planted" -> "planted";
            // Villagers API 3.11, the maintainer's rule of 2026-11-15: a starving villager values food over everything else.
            case "starving_keeps_food" -> "it is starving and will not part with food";
            case "village_starving_keeps_food" -> "someone in its village is starving, so the village is keeping its food";
            // No judgement came back for a paid errand, so it is not put to the player.
            case "quote_unavailable" -> "it cannot be worked out just now";
            // Villagers' ends of a fight it was asked for: the mob dead or gone, or Core's fight broken off.
            case "target_defeated" -> "the mob was beaten";
            case "fight_ended" -> "the fight broke off";
            case "not_placeable" -> "those are not blocks it will place";
            case "beside_door" -> "that is too close to a door";
            case "placed" -> "placed";
            // Villagers reads each cell again just before it goes (its 5995838); a change ends the request, the rest owed back.
            case "place_cell_changed", "plant_place_changed" -> "the ground there changed before it could be done";
            // Villagers does no favour for a player its resident dislikes (API 3.8).
            case "disliked" -> "it does not care to do them a favour";
            default -> code.replace('_', ' ');
        };
    }

    /** The place labels this turn's menu offers, by which a walk or a meeting names a place. */
    List<String> places() {
        return offer.places();
    }

    /** {@code minecraft:wheat_seeds} as the words {@code wheat seeds}. */
    static String words(String key) {
        return key.substring(key.indexOf(':') + 1).replace('_', ' ').toLowerCase(Locale.ROOT);
    }
}
