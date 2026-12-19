package ai.epic.minds.runtime.dialogue;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Recognizes a final spoken goodbye. A player may end a talk, or the resident may close a direct reply
 * after publication when the conversation has no outstanding question, action or player decision.
 *
 * <p>A pure deterministic English check, deliberately narrow because a false match would end a talk
 * mid-sentence while a miss only leaves it to walking away or the idle timeout.
 * The last clause of the message must be a farewell on its own, optionally opened by a filler such
 * as "ok" or "thanks" and closed by "for now" or the resident's name. A question, or a farewell
 * followed by more talk, does not count. No model is consulted and no text is retained.
 */
final class ConversationFarewell {
    private static final Pattern CLAUSE_BREAK = Pattern.compile("[.,!?;:]+");
    private static final Pattern FAREWELL = Pattern.compile(
            "(?:(?:ok|okay|alright|all right|well|right|thanks|thank you)\\s+)*"
                    + "(?:good ?bye|bye(?:[ -]bye)?|farewell|take care|so long|good ?night"
                    + "|see (?:you|ya)(?: (?:later|soon|around|tomorrow))?)"
                    + "(?:\\s+(?:now|then|for now|friend))?");

    private ConversationFarewell() {
    }

    /**
     * Reports whether a message ends the conversation.
     *
     * @param input the player's validated single-line message
     * @param residentName the resident's current name, ignored when it closes the last clause
     * @return true when the last clause is a farewell
     */
    static boolean isFarewell(String input, String residentName) {
        String message = input.toLowerCase(Locale.ROOT).strip();
        if (message.endsWith("?")) {
            return false;
        }
        String[] clauses = CLAUSE_BREAK.split(message);
        for (int index = clauses.length - 1; index >= 0; index--) {
            String clause = clauses[index].strip();
            if (clause.isEmpty()) {
                continue;
            }
            String name = residentName.toLowerCase(Locale.ROOT).strip();
            if (clause.equals(name) && index > 0) {
                continue;
            }
            if (clause.endsWith(" " + name)) {
                clause = clause.substring(0, clause.length() - name.length()).strip();
            }
            return FAREWELL.matcher(clause).matches();
        }
        return false;
    }
}
