package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Minds' own view of a bounded request that another plugin keep a resident in place for a talk.
 *
 * <p>This interface names no Villagers type, so {@code ActorMindPlugin} and {@link ConversationHolds}
 * load without the optional plugin; {@code VillagerConversationHolds} is the implementation and
 * {@code VillagersServiceRegistration} registers it as a Bukkit service. Minds only asks: the
 * provider decides what a hold does to the body. A granted hold need not be in force at once:
 * {@link #standing} says whether the resident has stopped for it. Every call is server-thread
 * only, must return promptly and report failure through its result rather than by throwing.
 */
public interface ResidentHoldPort {
    /**
     * How a hold request ended. Each status other than {@link #HELD} leaves a talk's first request
     * unheld; once a talk has been held, any but {@link #UNAVAILABLE} ends it with the resident's
     * goodbye ({@link ResidentFarewell}).
     */
    enum Status {
        /** The resident is held; a repeat request renews the same hold. */
        HELD,
        /**
         * The provider's own work is walking the resident and cannot be interrupted, so a hold
         * would not keep it in place. Asking again a little later usually succeeds.
         */
        BUSY,
        /** Another plugin holds the resident. */
        CONFLICT,
        /** The provider does not currently observe the resident. */
        NOT_FOUND,
        /** The provider cannot answer, including a call made off the server thread. */
        UNAVAILABLE
    }

    /**
     * Outcome of one hold request.
     *
     * @param status how the request ended
     * @param code the provider's stable result code, safe for operator logs
     * @param holdId the hold identity, present exactly when {@code status} is {@link Status#HELD}
     */
    record Result(Status status, String code, Optional<UUID> holdId) {
        public Result {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(holdId, "holdId");
            if (holdId.isPresent() != (status == Status.HELD)) {
                throw new IllegalArgumentException("A hold identity exists exactly when the resident is held.");
            }
        }

        /** A granted or renewed hold. */
        public static Result held(UUID holdId, String code) {
            return new Result(Status.HELD, code, Optional.of(holdId));
        }

        /** A refused or failed request. */
        public static Result refused(Status status, String code) {
            return new Result(status, code, Optional.empty());
        }
    }

    /**
     * How a granted hold stands: in force, or accepted while work its provider cannot interrupt
     * still moves the resident.
     *
     * @param effective whether the resident has stopped for the hold
     * @param code the provider's stable reason while it has not, such as
     *     {@code finishing_chest_trip}; empty once effective
     */
    record Standing(boolean effective, String code) {
        /** A hold in force. Also the answer for a hold that cannot be read: nothing is waited for. */
        public static final Standing EFFECTIVE = new Standing(true, "");

        public Standing {
            Objects.requireNonNull(code, "code");
        }

        /** A hold accepted but not yet in force. */
        public static Standing pending(String code) {
            return new Standing(false, code);
        }
    }

    /**
     * The owner ending a talk's hold for a reason of its own, mostly with a short grace before it
     * does, so that the resident can take its leave in its own words ("a natural
     * finish from the NPC"); {@link ResidentFarewell} decides what is said.
     *
     * @param reasonCode the owner's stable reason: {@link #TALK_TIME_UP}, {@link #DAY_OVER},
     *     {@link #FEEDS_NEIGHBOUR}, {@link #VILLAGE_ALARMED}, {@link #HOLD_ENDED} or another the
     *     owner adds later, which is taken as being called away
     * @param forName the resident it leaves to see to, by its own display name; never a player's
     * @param atTick the server tick the hold ends at
     * @param graceTicks the grace the owner gave before then, in server ticks; 0 for an end at once
     */
    record Leaving(String reasonCode, Optional<String> forName, long atTick, int graceTicks) {
        public Leaving {
            Objects.requireNonNull(reasonCode, "reasonCode");
            Objects.requireNonNull(forName, "forName");
            if (graceTicks < 0) {
                throw new IllegalArgumentException("A grace is no shorter than none.");
            }
        }
    }

    /** The owner's bound on a talk's whole length is reached. */
    String TALK_TIME_UP = "talk_time_up";
    /** The resident's own schedule has entered sleep, whether by day or night. */
    String DAY_OVER = "day_over";
    /** The resident goes to feed a neighbour at the edge of starving that nobody free can feed. */
    String FEEDS_NEIGHBOUR = "feeds_neighbour";
    /** The resident's village has raised an alarm; the hold ends at once. */
    String VILLAGE_ALARMED = "village_alarmed";
    /** Core committed to flight from a threat while Villagers held this exact resident. */
    String THREAT_FLIGHT = "threat_flight";
    /** Minds' own reason for a hold the owner has ended without a notice of why. */
    String HOLD_ENDED = "hold_ended";

    /**
     * Whether the owner is ending this hold for a reason of its own, or has ended it; empty when it
     * is not, or cannot say. Read on the server thread at each sweep. A refusal of a new hold for
     * one of those reasons comes back from {@link #hold} as {@code CONFLICT} with the reason as its
     * code, for a while after such an end.
     *
     * @param holdId identity from an earlier {@link Result#holdId()}
     */
    default Optional<Leaving> leaving(UUID holdId) {
        return Optional.empty();
    }

    /**
     * Starts or renews this plugin's hold on a resident.
     *
     * @param actorId Core actor identity of the resident
     * @param focusEntityId the entity the resident should face, the speaking player
     * @param maxTicks server ticks before the hold expires on its own unless renewed
     * @return the outcome
     */
    Result hold(UUID actorId, UUID focusEntityId, int maxTicks);

    /**
     * Reads whether a hold granted by {@link #hold} is in force yet. A provider that cannot tell,
     * or that puts every hold in force at once, answers {@link Standing#EFFECTIVE}.
     *
     * @param holdId identity from an earlier {@link Result#holdId()}
     */
    default Standing standing(UUID holdId) {
        return observedStanding(holdId).orElse(Standing.EFFECTIVE);
    }

    /** An actual active owner hold. Missing owner evidence cannot authorize an unsolicited greeting. */
    default Optional<Standing> observedStanding(UUID holdId) {
        return Optional.empty();
    }

    /**
     * Ends a hold early.
     *
     * @param holdId identity from an earlier {@link Result#holdId()}
     * @return true when the hold is over, including one that had already ended; on false it still
     *     expires on its own
     */
    boolean release(UUID holdId);
}
