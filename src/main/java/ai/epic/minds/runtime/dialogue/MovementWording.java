package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Narrow English publication check for literal player-directed approach/follow commitments.
 * It recognizes the observed failure forms, not all possible promises or natural language.
 * An available menu or accepted request never certifies a route, execution or arrival. This
 * check grants no authority, reads no actor and replaces no words; unsafe replies are refused.
 * Proper future meetings, conditional goods deals and figurative "come up with" remain separate.
 */
final class MovementWording {
    private static final Pattern COMMITMENT = Pattern.compile(
            "\\bi(?:['\u2019]ll| will| shall| am going to|['\u2019]m going to)\\s+"
            + "(?:(try\\s+(?:to|and))\\s+)?"
            + "((?:come|walk)(?:\\s+(?:right|straight))?\\s+(?:over|out)(?:\\s+to\\s+you)?"
            + "|(?:come|walk|go|move)\\s+to\\s+you|follow\\s+you)\\b(?!\\s+to\\s+(?!you\\b))", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXECUTION = Pattern.compile(
            "\\bi(?:['\u2019]m| am)\\s+(?:(?:coming|walking|moving|going)\\s+(?:over|out\\s+to\\s+you|to\\s+you)"
            + "|on\\s+my\\s+way(?:\\s+to\\s+you)?)\\b(?!\\s+to\\s+(?!you\\b))", Pattern.CASE_INSENSITIVE);

    private MovementWording() { }

    /** The parsed forms only; no identifier, actor state, provider result or inferred path is retained. */
    record Claims(boolean unqualified, List<Kind> attempts) {
        Claims { attempts = List.copyOf(attempts); }

        boolean needsCurrentMenu() { return !unqualified && !attempts.isEmpty(); }

        boolean refused(Optional<ActionMenu> menu, Optional<ProposedAction> proposal) {
            if (unqualified) { return true; }
            if (attempts.isEmpty()) { return false; }
            if (menu.isEmpty() || proposal.isEmpty()) { return true; }
            var resolved = menu.orElseThrow().resolve(proposal.orElseThrow());
            return !(resolved instanceof ActionMenu.Resolution.Request request)
                    || attempts.stream().anyMatch(kind -> kind != request.kind());
        }
    }

    static Claims inspect(String text) {
        var attempts = new ArrayList<Kind>();
        boolean unqualified = EXECUTION.matcher(text).find();
        var matcher = COMMITMENT.matcher(text);
        while (matcher.find()) {
            if (matcher.group(1) == null) {
                unqualified = true;
            } else {
                attempts.add(matcher.group(2).toLowerCase(java.util.Locale.ROOT).startsWith("follow")
                        ? Kind.FOLLOW : Kind.COME_HERE);
            }
        }
        return new Claims(unqualified, attempts);
    }
}
