package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Operator-only evidence of the production price-word check against current owner terms.
 * No candidate is spoken, generated, stored, quoted or submitted as a request. The public
 * owner offer still gates the input and ordinary bargain/craft ambiguity is preserved.
 */
public final class StatedPriceProof {
    private final Supplier<Optional<ResidentActionPort>> ports;

    public StatedPriceProof(Supplier<Optional<ResidentActionPort>> ports) {
        this.ports = Objects.requireNonNull(ports, "ports");
    }

    /** Called only by the permission-checked command on the server thread. */
    public List<String> inspect(UUID actor, UUID buyer, String item, boolean perItem) {
        if (!item.matches("[a-z0-9_.-]+:[a-z0-9_/.-]+")) {
            return blocked("invalid_item");
        }
        try {
            Optional<ResidentActionPort> found = Objects.requireNonNull(ports.get(), "port");
            if (found.isEmpty()) {
                return blocked("actions_unavailable");
            }
            ResidentActionPort port = found.orElseThrow();
            var offer = Objects.requireNonNull(port.offer(actor, buyer), "offer");
            if (offer.isEmpty() || !offer.orElseThrow().available().contains(Kind.SELL_FROM_STORE)) {
                return blocked("store_not_offered");
            }
            Optional<Prices> store = Objects.requireNonNull(port.storePrices(actor, buyer), "store");
            Optional<Terms> line = store.stream().flatMap(prices -> prices.sells().stream())
                    .filter(term -> term.itemKey().equals(item) && term.available() > 0).findFirst();
            if (line.isEmpty()) {
                return blocked("no_current_term");
            }
            Terms term = line.orElseThrow();
            if (term.currency() >= 9999 || term.items() > 9999) {
                return blocked("outside_word_check_range");
            }
            Optional<Prices> own = offer.orElseThrow().available().contains(Kind.TRADE)
                    || offer.orElseThrow().available().contains(Kind.GIVE)
                    ? Objects.requireNonNull(port.prices(actor, buyer), "own") : Optional.empty();
            var craft = offer.orElseThrow().available().contains(Kind.CRAFT_TO_ORDER)
                    ? Objects.requireNonNull(port.craftOffer(actor, buyer), "craft") : Optional.<ResidentActionPort.CraftOffer>empty();
            ActionMenu menu = new ActionMenu(offer.orElseThrow(), ActionSenses.NOTHING,
                    Optional.empty(), Optional.empty(), own, store, craft);
            if (perItem && term.items() == 1) {
                return blocked("single_item_unit");
            }
            int wrong = perItem ? term.currency() : term.currency() + 1;
            String thing = ActionMenu.words(term.itemKey());
            String money = ActionMenu.words(store.orElseThrow().currencyKey());
            String candidate = perItem ? "The store's " + thing + " go for " + wrong + " " + money + " each."
                    : term.items() + " " + thing + " for " + wrong + " " + money + "s.";
            StatedPrices.Checked checked = StatedPrices.checked(candidate, "", List.of(), Optional.of(menu));
            if (checked.corrections().size() != 1 || checked.text().isEmpty()) {
                return blocked("ambiguous_or_unchecked");
            }
            StatedPrices.Correction correction = checked.corrections().getFirst();
            if (!correction.kind().equals(perItem ? "store_unit" : "store") || correction.stated() != wrong
                    || correction.price() != term.currency() || correction.dropped()
                    || checked.text().orElseThrow().equals(candidate)) {
                return blocked("unexpected_correction");
            }
            return List.of("Price proof result=PASS_mended kind=" + correction.kind() + " actor=" + actor + " buyer=" + buyer,
                    "item=" + term.itemKey() + " unit_items=" + term.items() + " stated=" + wrong
                            + " owner_price=" + term.currency() + " corrections=1 unit_mode=" + (perItem ? "each" : "lot"),
                    "scope=current public owner terms plus production word check; candidate_not_published=true "
                            + "model_calls=0 requests=0 consent=none mutation=none");
        } catch (RuntimeException | LinkageError failure) {
            return blocked("read_failed");
        }
    }

    private static List<String> blocked(String code) {
        return List.of("Price proof result=BLOCKED code=" + code + "; no candidate published or action submitted");
    }
}
