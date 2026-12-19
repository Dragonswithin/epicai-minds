package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import java.util.Objects;

/**
 * Decides, for the first line of a conversation, whether the resident has stopped for it yet.
 *
 * <p>A behavior owner may accept a conversation hold while work it cannot interrupt still walks
 * the resident: a pickup, a chest trip, a craft. Asking a model then would pay for a reply the
 * resident is no longer there to give. {@link PlayerDialogueService} therefore keeps one of these
 * for a conversation's opening turn and calls {@link #advance} with the hold's
 * {@link Standing} until it answers {@link Step#PROCEED}. This owner holds the policy: which
 * pending reasons are worth waiting for, how long before the player is told, and when to give up.
 *
 * <p>Only finishing a task is waited for. A resident that is merely being stopped
 * ({@code stopping}) stands still within half a second, sooner than any reply, and one in bed, on
 * raid duty or in a reflex (fleeing, fighting) is not about to become free: for all of those the
 * turn proceeds at once and the resident answers as it is. An unknown reason is waited for, since
 * a newer owner may add tasks. Elapsed time is counted in server ticks handed in by the caller;
 * one instance serves one turn and is not thread-safe.
 */
final class HoldWait {
    /** Ticks of waiting after which the player is told what the resident is finishing: ten seconds. */
    static final int TELL_TICKS = 200;
    /** Ticks of waiting after which the turn is given up: thirty seconds. */
    static final int GIVE_UP_TICKS = 600;

    /** What the caller does next. */
    enum Step {
        /** The resident has stopped, or will not: ask the model now. */
        PROCEED,
        /** Keep waiting. */
        WAIT,
        /** Keep waiting, and tell the player once what the resident is finishing. */
        TELL,
        /** The resident is still not free: end the turn without asking a model. */
        GIVE_UP
    }

    private int waited;
    private boolean told;
    private boolean everWaited;

    /**
     * Counts the ticks since the last call and decides the next step.
     *
     * @param standing how the conversation's hold stands now
     * @param elapsedTicks server ticks since the previous call for this turn, zero for the first
     */
    Step advance(Standing standing, int elapsedTicks) {
        Objects.requireNonNull(standing, "standing");
        if (standing.effective() || !waitsFor(standing.code())) {
            return Step.PROCEED;
        }
        everWaited = true;
        waited += Math.max(0, elapsedTicks);
        if (waited >= GIVE_UP_TICKS) {
            return Step.GIVE_UP;
        }
        if (!told && waited >= TELL_TICKS) {
            told = true;
            return Step.TELL;
        }
        return Step.WAIT;
    }

    /** Whether any call so far found the resident still moving, so it may have gone some way off. */
    boolean everWaited() {
        return everWaited;
    }

    /** Whether a pending reason is one that passes on its own within the wait. */
    static boolean waitsFor(String code) {
        return switch (code) {
            case "stopping", "reflex", "in_bed", "on_duty" -> false;
            default -> true;
        };
    }

    /** What a resident with this pending reason is doing, to complete "Ada is ...". */
    static String doing(String code) {
        return switch (code) {
            case "finishing_field_work" -> "finishing a job in the fields";
            case "finishing_chest_trip" -> "fetching something from a chest";
            case "finishing_pickup" -> "picking something up";
            case "finishing_hand_over" -> "handing something to a neighbour";
            case "finishing_trade" -> "settling a trade with a neighbour";
            case "finishing_craft" -> "finishing a piece of work at the bench";
            case "finishing_gathering" -> "gathering";
            case "finishing_quarry_step" -> "finishing a job at the quarry";
            case "finishing_build" -> "finishing a bit of building";
            default -> "finishing a chore";
        };
    }
}
