package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Deal;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Goods;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerDealOutcome;
import ai.epic.villagers.api.VillagerEncounter;
import java.util.Optional;

/**
 * Projects the bargain a Villagers trade encounter carries ({@code VillagerEncounter.deal()}) into
 * the {@link Deal} a village talk puts words to.
 *
 * <p>Villagers decides a bargain between two residents by its own rule the moment they stand
 * together, and then has Core move the goods. Only an ended bargain has words: one that was
 * {@code STRUCK}, which Villagers reports only once the goods have changed hands, and one that
 * was {@code NO_DEAL}. One still {@code AGREED}, with the exchange under way, and one that
 * {@code FAILED} after agreement give nothing here, so {@link VillagerEncounters} leaves that
 * encounter out: a resident is never given words for a sale that then did not happen. Item keys
 * become plain words and the two parties become their character identities; no Villagers type
 * leaves this class.
 *
 * <p>It is apart from {@link VillagerEncounters} because it owns the projection of Villagers' deal
 * types alone. Pure and stateless.
 */
final class VillagerDealProjection {
    /** Villagers' code for a bargain not struck because the buyer could not spare the seller's price. */
    private static final String NOTHING_TO_PAY = "nothing_to_pay";

    private VillagerDealProjection() {
    }

    /** The ended bargain of a trade encounter; empty while it is undecided or under way, or when it failed. */
    static Optional<Deal> ended(VillagerEncounter encounter) {
        Optional<VillagerDeal> carried = encounter.deal();
        if (carried == null || carried.isEmpty()) {
            return Optional.empty();
        }
        VillagerDeal deal = carried.orElseThrow();
        boolean struck = deal.outcome() == VillagerDealOutcome.STRUCK;
        if (!struck && deal.outcome() != VillagerDealOutcome.NO_DEAL) {
            return Optional.empty();
        }
        return Optional.of(new Deal(deal.buyer().identityId(), deal.seller().identityId(),
                goods(deal.sellerGives().getFirst()), deal.buyerGives().stream().findFirst().map(VillagerDealProjection::goods),
                struck, !struck && NOTHING_TO_PAY.equals(deal.code()), deal.sellerFloor(), deal.buyerCeiling(),
                deal.rounds()));
    }

    private static Goods goods(ExchangeLine line) {
        String key = line.item().value();
        return new Goods(key.substring(key.indexOf(':') + 1).replace('_', ' '), line.amount());
    }
}
