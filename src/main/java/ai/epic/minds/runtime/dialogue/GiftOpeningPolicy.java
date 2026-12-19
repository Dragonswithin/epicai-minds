package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.event.CoreEventDetail;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Binds a direct gift request or physical use gesture to the intended resident and player. A greeting
 * can name only the current resident. Neither words nor opening authorize moving any goods.
 */
public final class GiftOpeningPolicy {
    public enum Gesture { TALK, GIFT_WINDOW, IGNORE }
    private static final Pattern INTENT = Pattern.compile(
            "^(?:please[, ]+)?(?:i (?:want|would like|wish) to|i'd like to|(?:can|may|could) i|let me) "
                    + "(?:give|offer) you (?:a (?:gift|present)|(?:some )?food|something|this(?: [a-z ]{1,60})?"
                    + "|these(?: [a-z ]{1,60})?)(?: for free)?[.!?]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern BROUGHT = Pattern.compile(
            "^i(?: have| brought| have brought|'ve brought) (?:a (?:gift|present) for you|you a (?:gift|present))[.!?]*$",
            Pattern.CASE_INSENSITIVE);
    /**
     * Plain statements that something of the speaker's is for the resident, as the whole line after a
     * short lead-in ("oh then", "that's what I'm here for"): "I do have a stone hoe to give you",
     * "you can have the hoe". A name or "said" before it is not a lead-in. Added after
     * the maintainer's three such lines to Vance on Modded01 (2026-12-06) drew a trade clarification instead of
     * the gift window.
     */
    private static final Pattern STATED_GIFT = Pattern.compile(
            "^(?:(?:oh|well|yes|yeah|sure|ok|okay|then|so|and|that's what i'm here for)[, ]+)*"
                    + "(?:i (?:do )?have|i've got|i got|i brought|i've brought) (?:a|an|some|the|this|my|these) "
                    + "[a-z ]{1,60}? (?:to give (?:to )?you|for you)"
                    + "(?:,? (?:friend|for free|now|then|please))?[.!?]*$"
                    + "|^(?:(?:oh|well|yes|yeah|sure|ok|okay|then|so|and)[, ]+)*you can (?:have|keep) "
                    + "(?:it|them|(?:a|an|some|the|this|that|my|these|those) [a-z ]{1,60}?)"
                    + "(?:,? (?:friend|for free|now|then|please))?[.!?]*$",
            Pattern.CASE_INSENSITIVE);
    /** "It's a gift", allowed after a leading "no" that corrects the resident ("no, it's a gift"). */
    private static final Pattern IS_A_GIFT = Pattern.compile(
            "^(?:no|oh|well|ok|okay|sure)?[, ]*(?:it's|it is|that's|that is|this is|its) (?:a|my) (?:gift|present)"
                    + "(?: for you| to you)?(?:,? (?:no charge|for free|free))?[.!?]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONDITIONAL_OR_NEGATIVE = Pattern.compile(
            "\\b(?:not|no|never|if|unless|trade|exchange|pay|paid|price|cost|sell|emeralds?|diamonds?|return|"
                    + "don't|won't|can't|cannot|wouldn't)\\b",
            Pattern.CASE_INSENSITIVE);

    private GiftOpeningPolicy() { }

    /** Physical key bindings are Paper's concern; callers use Player.isSneaking, never a hardcoded key. */
    public static Gesture gesture(CoreEventDetail.InteractionAction action, boolean sneaking) {
        return action != CoreEventDetail.InteractionAction.USE ? Gesture.IGNORE
                : sneaking ? Gesture.GIFT_WINDOW : Gesture.TALK;
    }

    /**
     * Conservative explicit English forms, not a general intent classifier. The normal gesture
     * remains available when wording is ambiguous. No model line, heard history or memory is read.
     */
    public static Optional<Request> from(PublishedDialogue spoken, DialogueTarget captured) {
        Objects.requireNonNull(spoken); Objects.requireNonNull(captured);
        if (!spoken.playerSpoke() || !spoken.playerId().equals(captured.playerId())
                || !spoken.actorId().equals(captured.actorId()) || !spoken.characterId().equals(captured.characterId())) {
            return Optional.empty();
        }
        return explicit(spoken.playerLine(), captured.residentName())
                ? Optional.of(new Request(spoken.turnId(), captured)) : Optional.empty();
    }

    /** Evaluates only the current player's words before including the real gift-window capability in their prompt. */
    static boolean explicit(String currentLine, String residentName) {
        String greeting = "^(?:hi|hello|hey)(?:\\s*,\\s*|\\s+)" + Pattern.quote(residentName)
                + "(?:[,.!]+\\s*|\\s+)";
        String line = Pattern.compile(greeting, Pattern.CASE_INSENSITIVE).matcher(currentLine.strip())
                .replaceFirst("");
        if (IS_A_GIFT.matcher(line.strip()).matches()) {
            return true;
        }
        return !CONDITIONAL_OR_NEGATIVE.matcher(line).find()
                && (INTENT.matcher(line).matches() || BROUGHT.matcher(line).matches()
                || STATED_GIFT.matcher(line.strip()).matches());
    }

    /** A current-turn opening witness, not a financial approval, item list or durable memory. */
    public static final class Request {
        private final UUID turnId;
        private final DialogueTarget captured;

        private Request(UUID turnId, DialogueTarget captured) { this.turnId = turnId; this.captured = captured; }

        /** Missing/retired turns, another player or any replaced actor/character/body fail closed. */
        public boolean mayOpenFor(UUID requestedPlayer, DialogueTarget current, Optional<UUID> currentTurn) {
            return captured.playerId().equals(requestedPlayer) && captured.equals(current)
                    && currentTurn.filter(turnId::equals).isPresent();
        }
    }
}
