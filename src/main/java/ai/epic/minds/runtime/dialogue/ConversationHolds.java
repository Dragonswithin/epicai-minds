package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Result;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Status;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Owns the hold state of each open conversation with a resident and what a refused hold means.
 *
 * <p>{@link PlayerDialogueService} decides when a conversation is open, opens one {@link Hold} for
 * it, however many players join it, calls {@link Hold#renew()} every {@link #RENEW_TICKS} and
 * {@link Hold#turnTo} when another player speaks; this owner decides how a hold is requested and
 * what each outcome does. Each request asks for {@link #REQUEST_TICKS}, well inside Villagers'
 * request limit, so a talk is a chain of short requests and a hold whose release failed lapses
 * within a minute; how long the chain may run is bounded by {@link ResidentFarewell}. A proactive first word requires a live Villagers hold.
 * Its lease ({@link #openBriefly}) renews through generation and the reply window and is
 * lengthened for the same player on right-click. For a conversation the player initiated, {@code CONFLICT}, {@code NOT_FOUND} and {@code UNAVAILABLE} leave the conversation
 * running unheld and tell the player once per change, and the next renewal tries
 * again, so a hold another plugin gives up is taken within {@link #RENEW_TICKS}. The one exception
 * are {@code BUSY} on a conversation's first request ({@link Hold#busy}): the resident is being
 * walked by work that will not stop, it would be out of reach before it could answer, and
 * {@link PlayerDialogueService} declines to open the talk before any model request is made; and a
 * first request refused because the resident's owner has just ended its talk for a reason of its
 * own ({@link Hold#leftFor}, a {@code CONFLICT} whose code is one of {@link ResidentHoldPort}'s
 * end reasons), which the talk is not opened for either. Once a talk has been held, its owner
 * ending the hold or refusing to renew it ({@code BUSY}, {@code CONFLICT}, {@code NOT_FOUND}) is
 * the resident having to go: {@link Hold#leaving} reports it and {@link ResidentFarewell} ends the
 * talk with the resident's goodbye, so the player is not told it may walk off;
 * {@code UNAVAILABLE} after a hold is still only told. A granted hold may not be
 * in force yet ({@link Hold#standing}); {@link HoldWait} decides what the conversation does about
 * that. Every change of outcome,
 * the first included, leaves one operator line,
 * {@code Resident hold: outcome=<held|busy|conflict|not_found|unavailable> code=<provider code>
 * player=<uuid> actor=<uuid>}, and so does a granted hold that a task keeps from taking effect
 * ({@code outcome=pending code=finishing_chest_trip}) and its taking effect afterwards
 * ({@code outcome=in_force}). Those two are written only when the conversation asks
 * ({@link Hold#standing}), which it does as it opens and while a spoken line waits for the
 * resident: a conversation in which nothing is said logs {@code pending} and nothing after it,
 * and that silence says nothing about how long the resident took. An absent
 * {@link ResidentHoldPort} (Villagers not enabled) is silent: there is nothing to report.
 *
 * <p>Requests run only on the server thread. A hold is otherwise skipped, and a release that
 * arrives on another thread (late cancellation can retire a session from a provider thread) is
 * posted to the server thread; if that post fails the hold expires on its own. Requests are
 * serialized by {@link PlayerDialogueService}'s monitor, and the release flag lets a late release
 * stop further renewals from any thread. Provider failures never reach the caller.
 */
public final class ConversationHolds {
    /** Ticks each hold request lasts (one minute), inside Villagers' request limit. */
    public static final int REQUEST_TICKS = 1_200;
    /** Ticks between renewals (ten seconds): a held talk survives five missed renewals. */
    public static final int RENEW_TICKS = 200;
    /**
     * Ticks requested for a proactive greeting (thirty seconds), renewed during generation and the reply window. It is
     * lengthened to the ordinary talk hold when the player right-clicks ({@link Hold#lengthen}).
     */
    public static final int FIRST_WORD_TICKS = 600;

    private final Supplier<Optional<ResidentHoldPort>> ports;
    private final BooleanSupplier serverThread;
    private final Consumer<Runnable> dispatchMain;
    private final Consumer<String> operatorLog;

    /**
     * Retains collaborators; nothing is requested until a conversation opens.
     *
     * @param ports the current hold provider, read on the server thread for each request
     * @param serverThread whether the caller is on the server thread
     * @param dispatchMain posts work to the server thread
     * @param operatorLog receives one bounded line for each change of a hold's outcome and for a
     *     release that failed
     */
    public ConversationHolds(Supplier<Optional<ResidentHoldPort>> ports, BooleanSupplier serverThread,
            Consumer<Runnable> dispatchMain, Consumer<String> operatorLog) {
        this.ports = Objects.requireNonNull(ports, "ports");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.operatorLog = Objects.requireNonNull(operatorLog, "operatorLog");
    }

    /** The original encounter owns both holds. This inert handle cannot request, renew, turn or release either. */
    Hold ownedByEncounter(DialogueTarget target) {
        Hold hold = new Hold(target);
        hold.released = true;
        return hold;
    }

    /** Requests the first hold for a conversation that has just opened. */
    Hold open(DialogueTarget target) {
        return open(target, REQUEST_TICKS);
    }

    /**
     * Requests the one brief hold of a resident's first word, {@link #FIRST_WORD_TICKS} long, which
     * Villagers may refuse like any other; it is lengthened to a conversation's only if the player
     * answers.
     */
    Hold openBriefly(DialogueTarget target) {
        return open(target, FIRST_WORD_TICKS);
    }

    private Hold open(DialogueTarget target, int ticks) {
        Hold hold = new Hold(Objects.requireNonNull(target, "target"));
        hold.requestTicks = ticks;
        hold.renew();
        hold.busyAtOpen = hold.lastStatus == Status.BUSY;
        return hold;
    }

    private Optional<ResidentHoldPort> port() {
        try {
            return ports.get();
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private void log(String line) {
        try {
            operatorLog.accept(line);
        } catch (RuntimeException ignored) {
            // A failed log line cannot change the conversation.
        }
    }

    /** One conversation's hold: its latest identity and the state the player was last told. */
    final class Hold {
        /** The resident and the player it faces: whoever spoke last. */
        private DialogueTarget target;
        private volatile UUID holdId;
        private Status lastStatus;
        private String lastPending;
        private boolean busyAtOpen;
        private volatile boolean released;
        /** Ticks each request of this hold asks: a conversation's, or a first word's brief one. */
        private int requestTicks = REQUEST_TICKS;
        /** Whether the resident was ever held for this talk. */
        private boolean wasHeld;
        /** The provider's code for the latest request. */
        private String lastCode = "";

        private Hold(DialogueTarget target) {
            this.target = target;
        }

        /**
         * Whether the first request found the resident walked by work that will not stop for a
         * talk. Nothing is held then, and the caller should not open the conversation.
         */
        boolean busy() {
            return busyAtOpen;
        }

        /**
         * The end reason for which the first request was refused, when the resident's owner has
         * just ended its talk for a reason of its own; the caller should not open the conversation.
         */
        Optional<String> leftFor() {
            return !wasHeld && lastStatus == Status.CONFLICT && ResidentFarewell.isEndReason(lastCode)
                    ? Optional.of(lastCode) : Optional.empty();
        }

        /** Reads the current active lease from Villagers; ordinary chat can tolerate uncertainty, an invitation cannot. */
        Optional<Standing> invitationStanding() {
            if (released || holdId == null || lastStatus != Status.HELD || !serverThread.getAsBoolean()) {
                return Optional.empty();
            }
            try {
                return port().flatMap(owner -> owner.observedStanding(holdId));
            } catch (RuntimeException | LinkageError unavailable) {
                return Optional.empty();
            }
        }

        /** Requires the current invitation's resident to remain stopped and free to hear an answer. */
        boolean keepsInvitation() {
            return invitationStanding().filter(Standing::effective).isPresent() && leaving().isEmpty();
        }

        /**
         * Whether the resident has stopped for this hold. A talk that is not held, a retired hold
         * and a provider that cannot be read all answer in force: there is nothing to wait for.
         */
        Standing standing() {
            UUID current = holdId;
            if (released || current == null || lastStatus != Status.HELD || !serverThread.getAsBoolean()) {
                return Standing.EFFECTIVE;
            }
            Standing standing;
            try {
                standing = port().map(provider -> Objects.requireNonNull(provider.standing(current), "standing"))
                        .orElse(Standing.EFFECTIVE);
            } catch (RuntimeException | LinkageError failure) {
                return Standing.EFFECTIVE;
            }
            if (!standing.effective() && HoldWait.waitsFor(standing.code())) {
                if (!standing.code().equals(lastPending)) {
                    lastPending = standing.code();
                    log("Resident hold: outcome=pending code=" + standing.code() + " player=" + target.playerId()
                            + " actor=" + target.actorId());
                }
            } else if (lastPending != null) {
                lastPending = null;
                log("Resident hold: outcome=in_force code=" + (standing.effective() ? "stopped" : standing.code())
                        + " player=" + target.playerId() + " actor=" + target.actorId());
            }
            return standing;
        }

        /**
         * Whether the resident's owner is ending this hold for a reason of its own; empty for a
         * talk that is not held, a retired hold, or an owner that cannot be read.
         */
        Optional<ResidentHoldPort.Leaving> leaving() {
            UUID current = holdId;
            if (released || current == null || !wasHeld || !serverThread.getAsBoolean()) {
                return Optional.empty();
            }
            Optional<ResidentHoldPort.Leaving> notice;
            try {
                notice = port().flatMap(provider -> Objects.requireNonNull(provider.leaving(current), "leaving"));
            } catch (RuntimeException | LinkageError failure) {
                notice = Optional.empty();
            }
            if (notice.isPresent() || !refusedAfterHeld()) {
                return notice;
            }
            // Its renewal refused, the resident goes now: no grace is known to stand.
            String reason = ResidentFarewell.isEndReason(lastCode) ? lastCode : ResidentHoldPort.HOLD_ENDED;
            return Optional.of(new ResidentHoldPort.Leaving(reason, Optional.empty(), 0, 0));
        }

        private boolean refusedAfterHeld() {
            return wasHeld && (lastStatus == Status.BUSY || lastStatus == Status.CONFLICT
                    || lastStatus == Status.NOT_FOUND);
        }

        /**
         * Has the resident face another player of the same conversation: the same hold, asked for
         * again with that player as its focus, which Villagers answers by turning the resident
         * within half a second. Later notices about the hold go to that player.
         */
        void turnTo(DialogueTarget speaker) {
            Objects.requireNonNull(speaker, "speaker");
            if (!speaker.actorId().equals(target.actorId()) || speaker.playerId().equals(target.playerId())) {
                return;
            }
            target = speaker;
            renew();
        }

        /** Whether the resident is held facing this player. */
        boolean facing(UUID playerId) {
            return target.playerId().equals(playerId);
        }

        /** Whether this is still a first word's hold, before a player opens the conversation. */
        boolean brief() {
            return requestTicks == FIRST_WORD_TICKS;
        }

        /** Makes a first word's brief hold a conversation's, now that the player has answered. */
        void lengthen() {
            if (brief()) {
                requestTicks = REQUEST_TICKS;
                renew();
            }
        }

        /** Requests or renews the hold; a retired or off-thread hold requests nothing. */
        void renew() {
            if (released || !serverThread.getAsBoolean()) {
                return;
            }
            Optional<ResidentHoldPort> port = port();
            if (port.isEmpty()) {
                return;
            }
            Result result;
            try {
                result = Objects.requireNonNull(
                        port.orElseThrow().hold(target.actorId(), target.playerId(), requestTicks), "result");
            } catch (RuntimeException | LinkageError failure) {
                result = Result.refused(Status.UNAVAILABLE, "hold_request_failed");
            }
            // A refused renewal keeps the old identity: that hold may still be running until it expires.
            result.holdId().ifPresent(id -> holdId = id);
            report(result);
        }

        private void report(Result result) {
            Status previous = lastStatus;
            lastStatus = result.status();
            lastCode = result.code();
            wasHeld |= result.status() == Status.HELD;
            if (previous == result.status()) {
                return;
            }
            log("Resident hold: outcome=" + result.status().name().toLowerCase(Locale.ROOT) + " code="
                    + result.code() + " player=" + target.playerId() + " actor=" + target.actorId());
        }

        /** Ends the hold once from any thread; only the server thread reaches the provider. */
        void release() {
            synchronized (this) {
                if (released) {
                    return;
                }
                released = true;
            }
            UUID current = holdId;
            if (current == null) {
                return;
            }
            if (serverThread.getAsBoolean()) {
                releaseOnServerThread(current);
                return;
            }
            try {
                dispatchMain.accept(() -> releaseOnServerThread(current));
            } catch (RuntimeException failure) {
                log("A resident conversation hold could not be released; it expires on its own.");
            }
        }

        private void releaseOnServerThread(UUID current) {
            boolean ended;
            try {
                if (!serverThread.getAsBoolean()) {
                    ended = false;
                } else {
                    Optional<ResidentHoldPort> port = port();
                    ended = port.isEmpty() || port.orElseThrow().release(current);
                }
            } catch (RuntimeException | LinkageError failure) {
                ended = false;
            }
            if (!ended) {
                log("A resident conversation hold could not be released; it expires on its own.");
            }
        }
    }
}
