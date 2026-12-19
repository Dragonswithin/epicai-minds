package ai.epic.minds.runtime.dialogue;

import java.util.Locale;
import java.util.regex.Pattern;

/** Checks generated claims about this visitor before dialogue publication, actions, or recollection.
 * A visible crouch describes the current pose. Only the visitor's own explicit account can
 * establish that they tried to sneak up. Unaffected sentences retain the resident's words. */
final class VisitorApproach {
    private static final Pattern SENTENCE = Pattern.compile("[^.!?]+[.!?]*|[.!?]+");
    private static final Pattern CLAIM = Pattern.compile(
            "\\byou (?:(?:really|almost|nearly|certainly|sure|quite) )*(?:startled|scared|spooked|surprised|frightened) me\\b"
            + "|\\byou (?:just |almost |nearly )?made me jump\\b"
            + "|\\byou (?:gave|give) me (?:quite )?a (?:start|fright|scare)\\b"
            + "|\\b(?:you(?:'re| are| were| just| certainly)?|don't|do not|why did you|why are you|no need to|stop) "
            + "(?:sneak|sneaking|sneaked|snuck|creep|creeping|crept|tiptoe|tiptoeing|tiptoed) (?:up(?= on (?:me|people|folks)| like that| again|[!.?,]|$)|around me|behind me)\\b"
            + "|\\bi (?:didn't|did not|never|hardly) (?:hear|see) you (?:coming|approach|creep|arrive)\\b"
            + "|\\bstanding so quiet like that\\b");
    private static final Pattern POSE = Pattern.compile("\\b(?:you(?:'re| are| were)|why are you) (?:still )?(?:crouching|crouched|sneaking)\\b");
    private static final Pattern ADMITTED_APPROACH = Pattern.compile(
            "(?:^|[.!]\\s*|,\\s*)(?:yes[, ]+)?i (?:did sneak|snuck|sneaked|crept) up on you\\b[^?!.]*[!.]?$");
    private static final Pattern STATED_POSE = Pattern.compile("(?:^|[.!]\\s*)(?:i'm|i am) crouching[.!]?$");

    private VisitorApproach() { }

    static String grounded(String reply, String playerInput, boolean visibleCrouch) {
        String input = normalized(playerInput);
        boolean approach = ADMITTED_APPROACH.matcher(input).find();
        boolean posture = visibleCrouch || STATED_POSE.matcher(input).find();
        var sentences = SENTENCE.matcher(reply);
        var kept = new StringBuilder();
        boolean changed = false;
        while (sentences.find()) {
            String original = sentences.group();
            String sentence = normalized(original);
            if ((!approach && CLAIM.matcher(sentence).find()) || (!posture && POSE.matcher(sentence).find())) {
                changed = true;
            } else {
                kept.append(original);
            }
        }
        return changed ? kept.toString().strip() : reply;
    }

    private static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replace('’', '\'').strip();
    }
}
