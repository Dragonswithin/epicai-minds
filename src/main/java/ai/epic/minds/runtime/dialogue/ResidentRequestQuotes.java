package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.ResidentActionPort.Ask;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Quote;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/** Reads the owner's terms and words a refused deal consistently before publication and at submission. */
final class ResidentRequestQuotes {
    private ResidentRequestQuotes() { }

    /**
     * A refused deal in three wordings: for the character's next prompt, for a private notice, and
     * {@code spoken}, the resident's own first-person line naming what its owner would take instead
     * (blank when the owner named no other terms). Every count in them is the owner's.
     */
    record Refusal(String nextTurn, String notice, String spoken) { }

    /** The behavior owner's judgement of a trade nobody has agreed to yet; empty when it gives none. */
    static Optional<Quote> quote(Optional<ResidentActionPort> owner, Ask ask) {
        try {
            return owner.flatMap(provider -> Objects.requireNonNull(switch (ask.kind()) {
                case SELL_FROM_STORE -> provider.storeQuote(ask.actorId(), ask.playerId(), ask.residentGives(),
                        ask.playerGives());
                case CRAFT_TO_ORDER -> provider.craftQuote(ask.actorId(), ask.playerId(),
                        ask.residentGives().getFirst(), ask.playerGives());
                case HIRE -> provider.hireQuote(ask.actorId(), ask.playerId(), ask.place().orElse(""), ask.minutes(),
                        ask.playerGives());
                case PLANT -> provider.plantQuote(ask.actorId(), ask.playerId(), ask.residentGives().getFirst().itemKey(),
                        ask.playerGives());
                case PLACE_BLOCKS -> provider.placeQuote(ask.actorId(), ask.playerId(), ask.playerGives().getFirst());
                default -> provider.quote(ask.actorId(), ask.playerId(), ask.residentGives(), ask.playerGives());
            }, "quote"));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    static Refusal refusal(DialogueTarget target, Ask ask, Quote judged) {
        String instead = !judged.playerGivesInstead().isEmpty()
                ? items(ask.residentGives()) + " would cost " + items(judged.playerGivesInstead())
                : !judged.residentGivesInstead().isEmpty()
                ? items(ask.playerGives()) + " could be traded for " + items(judged.residentGivesInstead()) : "";
        String why = ActionMenu.why(judged.refusal());
        boolean favour = ask.kind() == Kind.PLACE_BLOCKS
                || ask.kind() == Kind.PLANT && ask.playerGives().equals(ask.residentGives());
        String nextTurn = (favour ? "what you offered to do for them was not done, "
                : "the trade you proposed was not made, ") + why + (instead.isEmpty() ? "" : ": by your prices " + instead);
        String notice = target.residentName()
                + (favour ? " could not do that: " : " could not make that trade: ") + why
                + (instead.isEmpty() ? "." : ". By its prices " + instead + ".");
        String spoken = !judged.playerGivesInstead().isEmpty()
                ? "I can't do that, but " + items(ask.residentGives()) + " would cost you "
                        + items(judged.playerGivesInstead()) + "."
                : !judged.residentGivesInstead().isEmpty()
                ? "I can't do that, but for " + items(ask.playerGives()) + " I could give you "
                        + items(judged.residentGivesInstead()) + "." : "";
        return new Refusal(nextTurn, notice, spoken);
    }

    /** Each stack as a count and its item, plural when the count is not one ("2 emeralds", "3 bread"). */
    static String items(List<Stack> stacks) {
        return stacks.stream().map(stack -> MerchantSale.label(stack.count(), ActionMenu.words(stack.itemKey())))
                .collect(Collectors.joining(", "));
    }
}
