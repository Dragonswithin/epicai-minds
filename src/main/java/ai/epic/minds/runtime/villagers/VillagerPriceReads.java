package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.CraftOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.CraftTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireOffer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.HireTerms;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Quote;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerCraftOffer;
import ai.epic.villagers.api.VillagerHireOffer;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerTradeQuote;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Reads what a resident sells and buys, and has one exchange judged, through the bargaining reads
 * of Villagers' request service ({@code prices} and {@code quote}), and the same for what its
 * village's store spares ({@code storePrices} and {@code storeQuote}, API 3.4) and for what a crafter
 * makes to order ({@code craftOffer} and {@code craftQuote}, API 3.5) and for hiring a resident
 * ({@code hireOffer} and {@code hireQuote}, API 3.6), and its judgement of a planting
 * ({@code plantQuote}, API 3.7) and of a placing ({@code placeQuote}, API 3.9).
 *
 * <p>The figures are Villagers' own: it works a price out from the trade catalog, the resident's
 * wishes, what its role makes and its shrewdness, with no randomness, and judges a submitted
 * {@code TRADE} by the same rule. Prices are counted in emeralds ({@link #CURRENCY}). Both reads
 * are made as the conversation's holder, need no hold, store nothing in Villagers and are one
 * inventory read each; a refused or failed read is empty here, and the resident then talks
 * without a price list or the exchange is judged only when submitted. A quote's two counters are
 * passed on only for a price that was too low, which is the only case Villagers gives them for.
 *
 * <p>It is apart from {@link VillagerResidentActions}, which submits requests, because it owns
 * the projection of Villagers' bargaining types alone. Server thread only, as its caller ensures.
 * Stateless.
 */
final class VillagerPriceReads {
    /** The thing prices are counted in. */
    static final ItemKey CURRENCY = new ItemKey("minecraft:emerald");
    /** Villagers' refusal code for an exchange worth less to the resident than its ask. */
    static final String PRICE_TOO_LOW = "price_too_low";

    private VillagerPriceReads() {
    }

    static Optional<Prices> prices(EpicAiVillagersApi api, UUID actorId, UUID playerId) {
        return listed(api.requests().prices(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                CURRENCY));
    }

    private static Optional<Prices> listed(ApiResult<VillagerPriceList> result) {
        if (result == null || !result.succeeded()) {
            return Optional.empty();
        }
        VillagerPriceList list = result.value().orElseThrow();
        return Optional.of(new Prices(list.currency().value(), list.currencyCarried(),
                list.sells().stream().map(VillagerPriceReads::terms).toList(),
                list.buys().stream().map(VillagerPriceReads::terms).toList()));
    }

    static Optional<Quote> quote(EpicAiVillagersApi api, UUID actorId, UUID playerId, List<Stack> residentGives,
                                 List<Stack> playerGives) {
        return quoted(api.requests().quote(VillagerConversationHolds.HOLDER,
                new ActorId(actorId), playerId, lines(residentGives), lines(playerGives)));
    }

    /** What the village's store spares through this resident, at Villagers' prices (API 3.4). */
    static Optional<Prices> storePrices(EpicAiVillagersApi api, UUID actorId, UUID playerId) {
        return listed(api.requests().storePrices(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                CURRENCY));
    }

    /** Villagers' judgement of a sale from the store; both sides must name something. */
    static Optional<Quote> storeQuote(EpicAiVillagersApi api, UUID actorId, UUID playerId, List<Stack> storeGives,
                                      List<Stack> playerGives) {
        return quoted(api.requests().storeQuote(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                lines(storeGives), lines(playerGives)));
    }

    /** What a crafter makes to order, its prices and bills (API 3.5); empty when the read is refused. */
    static Optional<CraftOffer> craftOffer(EpicAiVillagersApi api, UUID actorId, UUID playerId) {
        ApiResult<VillagerCraftOffer> result = api.requests().craftOffer(VillagerConversationHolds.HOLDER,
                new ActorId(actorId), playerId, CURRENCY);
        if (result == null || !result.succeeded()) {
            return Optional.empty();
        }
        VillagerCraftOffer offer = result.value().orElseThrow();
        return Optional.of(new CraftOffer(offer.currency().value(), offer.makes().stream()
                .map(terms -> new CraftTerms(terms.item().value(), terms.items(), terms.currencyAmount(),
                        terms.available(), terms.bill().stream()
                        .map(line -> new Stack(line.item().value(), line.amount())).toList(), terms.estimatedTicks()))
                .toList(), offer.unavailable()));
    }

    /** Villagers' judgement of an order of one kind of item. */
    static Optional<Quote> craftQuote(EpicAiVillagersApi api, UUID actorId, UUID playerId, Stack made,
                                      List<Stack> playerGives) {
        return quoted(api.requests().craftQuote(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                new ExchangeLine(new ItemKey(made.itemKey()), made.count()), lines(playerGives)));
    }

    /** What a resident may be hired for, and its wage (API 3.6); empty when the read is refused. */
    static Optional<HireOffer> hireOffer(EpicAiVillagersApi api, UUID actorId, UUID playerId) {
        ApiResult<VillagerHireOffer> result = api.requests().hireOffer(VillagerConversationHolds.HOLDER,
                new ActorId(actorId), playerId, CURRENCY);
        if (result == null || !result.succeeded()) {
            return Optional.empty();
        }
        VillagerHireOffer offer = result.value().orElseThrow();
        Map<String, String> unavailable = new java.util.HashMap<>();
        offer.unavailable().forEach((work, code) -> unavailable.put(word(work), code));
        return Optional.of(new HireOffer(offer.currency().value(), offer.works().stream()
                .map(terms -> new HireTerms(word(terms.work()), terms.minutes(), terms.currencyAmount())).toList(),
                unavailable, offer.maxTicks() / VillagerRequestService.HIRE_MINUTE_TICKS));
    }

    /** Villagers' judgement of a hire for so many minutes. */
    static Optional<Quote> hireQuote(EpicAiVillagersApi api, UUID actorId, UUID playerId, String work, int minutes,
                                     List<Stack> playerGives) {
        return quoted(api.requests().hireQuote(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                work(work), minutes * VillagerRequestService.HIRE_MINUTE_TICKS, lines(playerGives)));
    }

    /** Villagers' judgement of a planting where the player looks now, which it remembers (API 3.7). */
    static Optional<Quote> plantQuote(EpicAiVillagersApi api, UUID actorId, UUID playerId, String itemKey,
                                      List<Stack> playerGives) {
        return quoted(api.requests().plantQuote(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                new ItemKey(itemKey), lines(playerGives)));
    }

    /** Villagers' judgement of a placing of the player's blocks from where it looks now (API 3.9). */
    static Optional<Quote> placeQuote(EpicAiVillagersApi api, UUID actorId, UUID playerId, Stack blocks) {
        return quoted(api.requests().placeQuote(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId,
                new ExchangeLine(new ItemKey(blocks.itemKey()), blocks.count())));
    }

    /** Villagers' work by this plugin's word for it. */
    static VillagerHireWork work(String word) {
        return VillagerHireWork.valueOf(word.toUpperCase(java.util.Locale.ROOT));
    }

    private static String word(VillagerHireWork work) {
        return work.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static Optional<Quote> quoted(ApiResult<VillagerTradeQuote> result) {
        if (result == null || !result.succeeded()) {
            return Optional.empty();
        }
        VillagerTradeQuote quote = result.value().orElseThrow();
        String refusal = quote.acceptable() ? "" : quote.refusal().orElse("refused");
        boolean tooLow = PRICE_TOO_LOW.equals(refusal);
        // Read by name, so a Villagers older than 3.11, which has no STARVING basis, reads as no hunger.
        boolean hungry = quote.playerLines().stream().anyMatch(line -> line.basis() != null
                && "STARVING".equals(line.basis().name()));
        return Optional.of(new Quote(quote.acceptable(), refusal,
                tooLow ? stacks(quote.counterPlayerGives()) : List.of(),
                tooLow ? stacks(quote.counterResidentGives()) : List.of(), hungry));
    }

    private static Terms terms(VillagerPriceTerms terms) {
        return new Terms(terms.item().value(), terms.items(), terms.currencyAmount(), terms.available());
    }

    private static List<ExchangeLine> lines(List<Stack> stacks) {
        return stacks.stream().map(stack -> new ExchangeLine(new ItemKey(stack.itemKey()), stack.count())).toList();
    }

    private static List<Stack> stacks(Optional<List<ExchangeLine>> counter) {
        return counter == null ? List.of() : counter.orElse(List.of()).stream()
                .map(line -> new Stack(line.item().value(), line.amount())).toList();
    }
}
