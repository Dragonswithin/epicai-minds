package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Formats action outcomes for {@link ConversationActions} and {@link DialogueTurns}.
 * The supplied sink receives identifiers, counts, item terms and reason codes,
 * not chat text. Logging is synchronous; sink failures never change a decision.
 */
final class ConversationDiagnostics {
    private final Consumer<String> log;

    ConversationDiagnostics(Consumer<String> log) {
        this.log = java.util.Objects.requireNonNull(log, "log");
    }

    /** Records the proposal before and after the gift speech check, without player words or inventories. */
    void giftNegotiation(DialogueTarget target, String modelKind, String source, String outcome, String reason,
                         Optional<ProposedAction> original, Optional<FreeFoodShare.Offer> food,
                         Optional<ActionMenu> captured, Optional<ActionMenu> current) {
        try {
            var asks = original.map(ProposedAction::asks).orElse(List.of());
            var lines = ActionMenu.asked(asks).orElse(List.of());
            boolean matches = lines.size() == 1 && food.filter(offer -> offer.key().equals(lines.getFirst().itemKey())).isPresent();
            log.accept("Gift negotiation: model=" + modelKind + " source=" + source + " outcome=" + outcome
                    + " player=" + target.playerId() + " actor=" + target.actorId() + " reason=" + reason
                    + " capturedTake=" + captured.filter(ActionMenu::takes).isPresent()
                    + " currentTake=" + current.filter(ActionMenu::takes).isPresent()
                    + " foodDeclared=" + food.isPresent() + " declaredShare=" + food.map(FreeFoodShare.Offer::share).orElse(0)
                    + " askLines=" + asks.size() + " askMatchesFood=" + matches
                    + " askCount=" + (asks.size() == 1 ? asks.getFirst().count() : 0));
        } catch (RuntimeException ignored) {
            // A diagnostic cannot issue or interfere with an approval.
        }
    }

    void replyLine(DialogueTarget target, String kind, String outcome) {
        try {
            log.accept("Resident proposal: kind=" + kind + " outcome=" + outcome
                    + " player=" + target.playerId() + " actor=" + target.actorId());
        } catch (RuntimeException ignored) {
            // Diagnostics cannot change a proposal, offer or player's consent.
        }
    }

    /** A proposal side for an operator's log: item and count only, reduced to safe characters, at most 9 lines. */
    static String lines(List<ProposedAction.Item> items) {
        return items.isEmpty() ? "none" : items.stream()
                .map(item -> item.item().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_:]", "_")
                        .substring(0, Math.min(40, item.item().length())) + "*" + item.count())
                .collect(java.util.stream.Collectors.joining("|"));
    }

    /**
     * Records that code replaced or cut the model's line before it was said, by stage and reason, with
     * lengths only: an operator can then tell which check answered for the resident. No words are logged.
     */
    void reworded(DialogueTarget target, String stage, String reason, String model, String said) {
        if (model.equals(said)) { return; }
        try {
            log.accept("Reply words: outcome=replaced stage=" + stage + " reason=" + reason + " model_chars="
                    + model.length() + " said_chars=" + said.length() + " player=" + target.playerId()
                    + " actor=" + target.actorId());
        } catch (RuntimeException failure) {
            // A logger that fails must not change what the resident says.
        }
    }

    /**
     * Logs a price a reply stated that was not the code's, and whether it was mended or its sentence
     * dropped: {@code Price words: outcome=<mended|dropped> kind=<for_pay|hire|store> stated=<n>
     * price=<n> player=<uuid> actor=<uuid>}, with no word of the reply.
     */
    void misstated(DialogueTarget target, StatedPrices.Correction correction) {
        try {
            log.accept("Price words: outcome=" + (correction.dropped() ? "dropped" : "mended") + " kind="
                    + correction.kind() + " stated=" + correction.stated() + " price=" + correction.price()
                    + " player=" + target.playerId() + " actor=" + target.actorId());
        } catch (RuntimeException failure) {
            // A logger that fails must not change what the resident says.
        }
    }

    /**
     * Logs a merchant proposal whose terms could not be said, so the turn published nothing:
     * {@code Merchant terms: outcome=unconfirmed kind=<trade|sell_from_store> gives=<item>x<n>,...
     * asks=<item>x<n>,... player=<uuid> actor=<uuid>}. Item names and counts only, with no word of
     * the visitor's line or the reply.
     */
    void unconfirmedTerms(DialogueTarget target, ProposedAction proposal) {
        merchantTerms(target, proposal, "unconfirmed");
    }

    /** As {@link #unconfirmedTerms}, for a proposal that was said as a counteroffer and opened no window:
     * {@code outcome=countered listing=<currency>:<item>:<items>/<price>/<spare>}, the owner's own listing of that good. */
    void counteredTerms(DialogueTarget target, ProposedAction proposal, String listing) {
        merchantTerms(target, proposal, "countered listing=" + listing);
    }

    private void merchantTerms(DialogueTarget target, ProposedAction proposal, String outcome) {
        try {
            java.util.function.Function<List<ProposedAction.Item>, String> lines = items -> items.isEmpty() ? "none"
                    : items.stream().map(line -> line.item().replace(' ', '_') + "x" + line.count())
                            .collect(java.util.stream.Collectors.joining(","));
            log.accept("Merchant terms: outcome=" + outcome + " kind=" + proposal.action() + " gives=" + lines.apply(proposal.gives())
                    + " asks=" + lines.apply(proposal.asks()) + " player=" + target.playerId() + " actor=" + target.actorId());
        } catch (RuntimeException failure) {
            // A logger that fails must not change what the resident says.
        }
    }

    /** One operator line: what was asked of which resident for which player, and what came of it. */
    void record(DialogueTarget target, Kind kind, String outcome, String code) {
        try {
            log.accept("Resident request: kind=" + (kind == null ? "none" : kind.word()) + " outcome=" + outcome
                    + " code=" + code + " player=" + target.playerId() + " actor=" + target.actorId());
        } catch (RuntimeException failure) {
            // A logger that fails must not change what the resident does.
        }
    }
}
