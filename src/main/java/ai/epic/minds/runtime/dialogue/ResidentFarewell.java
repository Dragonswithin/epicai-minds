package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.budget.SpendPacing;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Ends a conversation the resident must leave with the resident's own goodbye, fitted to why it
 * goes ("Talks should not be limited to 5 minutes change that to 10 with a
 * natural finish from the NPC even if it's just a simple I need to get to work or it's late I need
 * to run etc"; and earlier the same evening, of a starving neighbour: "Only for a starving
 * neighbour, saying so").
 *
 * <p>{@link PlayerDialogueService#sweep} calls {@link #check} for each conversation under its own
 * monitor once a sweep. An end is seen in one of two ways. The resident's owner says it is ending
 * the hold, why and with what grace ({@link ResidentHoldPort.Leaving}, read through
 * {@link ConversationHolds.Hold#leaving}): its own bound on a talk's length, the resident's night,
 * a starving neighbour, the village's alarm, or a hold it ended or would not renew. Or the talk
 * reaches Minds' own bound on its whole length ({@code dialogue.max-talk-minutes}), and
 * {@link #GRACE_TICKS} before it the resident takes its leave. Either way the end is the
 * gathering's ({@link Ending}), seen once; a first word's brief hold, which lapses unless the
 * player answers, is no end.
 *
 * <p>Once, for the player the resident faces, it has the service start a turn no player's line
 * asked for, a farewell, whose stage direction tells the resident why it must go (a neighbour by
 * the name its owner gives, a resident's, never a player's); its reply ends that player's part as a
 * goodbye does and is remembered with the rest. These are this session's bounds, not the maintainer's words:
 * the word is asked only while that player is in the talk and present, allowed to talk (a player
 * who is not has been let go by {@link ConversationUpkeep}), with no reply of theirs still being
 * written, one for each talk so ended, charged like a turn to that player, the actor and the server
 * (it is a turn), and not at all from spend pacing's first step ({@link SpendPacing#UNASKED}). A
 * reply of theirs still being written is waited for while {@link #MIN_WORD_TICKS} of the grace are
 * left. When there is no time for the model, pacing has cut unasked talk, the owner ends the hold
 * at once or the farewell turn fails or is too late, the resident says instead a short plain
 * goodbye chosen here from the reason ({@link Why#plain}): the maintainer's exception, for this one case, to
 * the rule that canned dialogue is only the busy fallback. A plain goodbye is shown as the
 * resident's line to the player and those in hearing and is never remembered. Nothing is said to a
 * first word nobody answered. No other player joins a talk that is ending
 * ({@code dialogue_resident_leaving}). When the grace has passed, every part still open ends, a farewell
 * still being written is dropped (it is let finish and charged). The resident's line stands alone. Each goodbye leaves one operator line, {@code Resident
 * farewell: said=<own|plain|none> why=<time_up|night|neighbour|alarm|called> [cause=<no_time|
 * reply_pending|pacing|not_asked|turn_failed|too_late|first_word_unanswered>] actor=<first 8 of the
 * actor id>}, and the talk's end its {@code Conversation ended: reason=resident_left_<why>}. State
 * is the gathering's; nothing here is thread-safe on its own.
 */
final class ResidentFarewell {
    /**
     * Ticks before Minds' own bound on a talk's length at which the resident takes its leave:
     * twenty seconds, so that its own words are the rule and the plain goodbye the exception. On
     * the test server (784 completed dialogue requests, 2026-11-10 to 2026-11-15) a reply took 1.6 s at the
     * median, 2.7 s at p90, 5.7 s at p99 and 10.6 s at most; Villagers' own notices give five.
     */
    static final int GRACE_TICKS = 400;
    /**
     * Fewest ticks of grace left in which the resident's own words are still asked for: three
     * seconds, a little over that p90.
     */
    static final int MIN_WORD_TICKS = 60;
    private static final int TICKS_PER_MINUTE = 1_200;

    /** Why a resident ends a talk: what it is told to say, its plain goodbye, and what the players are told. */
    enum Why {
        /** The talk has run its whole length. */
        TIME_UP("[You have talked a good while and must get back to your day now. Tell the one you are"
                + " talking with so briefly, in your own words, fitted to what you have to do next, and say"
                + " goodbye.]", "I'd best get back to work now. Goodbye!"),
        /** The resident's own schedule says it is time to sleep, by day or night. */
        SLEEP("[It is time for you to sleep, and you must end this talk now. Tell the one you are talking"
                + " with so briefly, in your own words, and say goodbye.]",
                "I need some sleep. Goodbye!"),
        /** A neighbour at the edge of starving needs feeding; {@code %s} is its name. */
        NEIGHBOUR("[You are needed: %s is starving, and you must go and feed them now. Tell the one you are"
                + " talking with so briefly, in your own words, and say goodbye.]",
                "Sorry, %s is starving and I must go and feed them. Goodbye!"),
        /** The resident's village has raised an alarm. */
        ALARM("[An alarm has gone up in your village and you must go now. Tell the one you are talking with"
                + " so in a few words, and say goodbye.]", "Something's wrong in the village, I have to go!"),
        /** The exact held resident is fleeing a real threat; it can give a warning without asking a model. */
        FLIGHT("", "Look out! I have to get away!"),
        /** Its owner ended or would not renew the hold for another reason. */
        CALLED("[You are needed elsewhere and must go now. Tell the one you are talking with so briefly, in"
                + " your own words, and say goodbye.]", "I'm needed elsewhere, I have to run. Goodbye!");

        private final String direction;
        private final String plain;

        Why(String direction, String plain) {
            this.direction = direction;
            this.plain = plain;
        }

        /** The reason a hold's owner gives, read as why the resident goes; an unknown one is being called away. */
        static Why of(String reasonCode) {
            if (ResidentHoldPort.TALK_TIME_UP.equals(reasonCode)) {
                return TIME_UP;
            }
            if (ResidentHoldPort.DAY_OVER.equals(reasonCode)) {
                return SLEEP;
            }
            if (ResidentHoldPort.FEEDS_NEIGHBOUR.equals(reasonCode)) {
                return NEIGHBOUR;
            }
            if (ResidentHoldPort.THREAT_FLIGHT.equals(reasonCode)) { return FLIGHT; }
            return ResidentHoldPort.VILLAGE_ALARMED.equals(reasonCode) ? ALARM : CALLED;
        }

        /** The stage direction for the resident's own goodbye. */
        String direction(String neighbour) {
            return String.format(direction, neighbour);
        }

        /** The short plain goodbye said when its own words cannot come. */
        String plain(String neighbour) {
            return String.format(plain, neighbour);
        }

        /** The reason code of a talk so ended, for its {@code Conversation ended:} line. */
        String reason() {
            return "resident_left_" + name().toLowerCase(java.util.Locale.ROOT);
        }

    }

    /** One conversation's end once seen: why, the grace left, and the goodbye asked for. */
    static final class Ending {
        final Why why;
        final String neighbour;
        int ticksLeft;
        boolean asked;
        /** The farewell turn asked of the model, or null. */
        DialogueSession.Turn word;
        /** Whether a goodbye has been said, the resident's own or the plain one. */
        boolean said;
        /** Whether the grace is out and the talk is being ended, so a word still being written is too late. */
        boolean closing;

        Ending(Why why, String neighbour, int ticksLeft) {
            this.why = why;
            this.neighbour = neighbour;
            this.ticksLeft = ticksLeft;
        }
    }

    private final PlayerDialogueService service;
    private final DialogueEvidence evidence;
    private final PlayerDialoguePort port;
    private final BooleanSupplier serverThread;
    private final Consumer<Runnable> dispatchMain;
    private final int maxTalkTicks;
    private final Consumer<String> log;

    ResidentFarewell(PlayerDialogueService service, DialogueEvidence evidence, PlayerDialoguePort port,
                     BooleanSupplier serverThread, Consumer<Runnable> dispatchMain, int maxTalkMinutes,
                     Consumer<String> log) {
        this.log = Objects.requireNonNull(log, "log");
        this.service = Objects.requireNonNull(service, "service");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.port = Objects.requireNonNull(port, "port");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.maxTalkTicks = maxTalkMinutes * TICKS_PER_MINUTE;
    }

    /** Whether a hold refusal's code is one of the owner's reasons for ending a talk. */
    static boolean isEndReason(String code) {
        return ResidentHoldPort.TALK_TIME_UP.equals(code) || ResidentHoldPort.DAY_OVER.equals(code)
                || ResidentHoldPort.FEEDS_NEIGHBOUR.equals(code) || ResidentHoldPort.VILLAGE_ALARMED.equals(code)
                || ResidentHoldPort.THREAT_FLIGHT.equals(code);
    }

    /** Ends the original held gathering before movement can be mistaken for a departing player.
     * Only Villagers' actual flight reason permits the warning. An ignored invitation uses the
     * original addressee and overhead audience. A pending first word that nobody heard leaves silently. */
    boolean fled(Gathering gathering, Optional<ResidentHoldPort.Leaving> leaving) {
        if (leaving.filter(end -> ResidentHoldPort.THREAT_FLIGHT.equals(end.reasonCode())).isEmpty()) {
            return false;
        }
        DialogueSession facing = facing(gathering);
        Ending ending = new Ending(Why.FLIGHT, "", 0);
        boolean alreadySaid = gathering.ending != null && gathering.ending.said;
        gathering.ending = ending;
        ending.said = true;
        if (!alreadySaid && !(facing.firstWordUnanswered && facing.pending != null && facing.pending.firstWord)) {
            DialogueSession listener = facing.target.equals(evidence.captureHeard(facing.target)) ? facing
                    : gathering.members.stream().filter(member -> member != facing
                            && member.target.equals(evidence.captureHeard(member.target))).findFirst().orElse(null);
            if (listener != null) {
                plainGoodbye(listener, ending, "flight");
            } else {
                line("none", ending, " cause=out_of_earshot", facing);
            }
        } else if (!alreadySaid) {
            line("none", ending, " cause=first_word_unpublished", facing);
        }
        close(gathering, ending);
        return true;
    }

    /** Counts the talk's length, looks once a sweep for its end, and keeps the grace. */
    void check(Gathering gathering, Optional<ResidentHoldPort.Leaving> leaving) {
        if (gathering.members.isEmpty()) {
            return;
        }
        gathering.ageTicks += PlayerDialogueService.SWEEP_PERIOD_TICKS;
        Ending ending = gathering.ending;
        if (ending == null) {
            if (gathering.hold.brief()) {
                return; // A first word's brief hold is meant to lapse unless the player answers.
            }
            ending = noticed(gathering, leaving);
            if (ending == null) {
                return;
            }
            gathering.ending = ending;
        } else {
            ending.ticksLeft -= PlayerDialogueService.SWEEP_PERIOD_TICKS;
        }
        if (!ending.asked) {
            ask(gathering, ending);
        }
        if (ending.ticksLeft <= 0) {
            close(gathering, ending);
        }
    }

    /**
     * Says the plain goodbye for the farewell turn of an end that failed or was dropped before its
     * words were out; the service calls it for every farewell turn that finishes unpublished (a
     * published one never reaches it).
     */
    String unsaid(DialogueSession.Turn turn) {
        Ending ending = turn.session.gathering.ending;
        // The word is not yet noted while it is being started: a turn refused at once ends inside that call.
        if (ending != null && turn.farewell && ending.asked && !ending.said
                && (ending.word == turn || ending.word == null)) {
            ending.said = true;
            plainGoodbye(turn.session, ending, ending.closing ? "too_late" : "turn_failed");
            return ending.why.reason();
        }
        return ending != null && ending.word == turn ? ending.why.reason() : "goodbye";
    }

    /**
     * Why a farewell turn whose reply was published ends its player's part: the resident's own
     * goodbye of an end ({@code resident_left_<why>}, logged as said in its own words), or the
     * player's goodbye ({@code goodbye}).
     */
    String spoken(DialogueSession.Turn turn) {
        Ending ending = turn.session.gathering.ending;
        if (ending == null || ending.word != turn) {
            return "goodbye";
        }
        ending.said = true;
        line("own", ending, "", turn.session);
        return ending.why.reason();
    }

    private Ending noticed(Gathering gathering, Optional<ResidentHoldPort.Leaving> leaving) {
        if (leaving.isPresent()) {
            ResidentHoldPort.Leaving notice = leaving.orElseThrow();
            String neighbour = notice.forName().filter(name -> !name.isBlank()).map(String::strip).orElse("a neighbour");
            return new Ending(Why.of(notice.reasonCode()), neighbour, notice.graceTicks());
        }
        if (gathering.ageTicks >= maxTalkTicks - GRACE_TICKS) {
            return new Ending(Why.TIME_UP, "a neighbour", GRACE_TICKS);
        }
        return null;
    }

    private void ask(Gathering gathering, Ending ending) {
        DialogueSession facing = facing(gathering);
        if (facing.beganWithInvitation && !facing.playerSpoke) {
            ending.asked = true; // A click opts into chat; silence after an invitation needs no paid farewell.
            ending.said = true;
            line("none", ending, " cause=first_word_unanswered", facing);
            return;
        }
        boolean time = ending.ticksLeft >= MIN_WORD_TICKS;
        if (facing.pending != null && time) {
            return; // Its reply to the player's own line is still being written: it is asked once that is out.
        }
        ending.asked = true;
        if (time && facing.pending == null && evidence.presence(facing) == PlayerDialoguePort.Presence.PRESENT
                && service.pacingStep(facing.target.playerId()) < SpendPacing.UNASKED
                && service.farewellNobodyAsked(facing, ending.why.direction(ending.neighbour))) {
            ending.word = facing.pending;
            return;
        }
        ending.said = true;
        plainGoodbye(facing, ending, facing.pending != null ? "reply_pending" : !time ? "no_time"
                : service.pacingStep(facing.target.playerId()) >= SpendPacing.UNASKED ? "pacing" : "not_asked");
        ending.ticksLeft = 0; // Said: nothing more is waited for.
    }

    private void close(Gathering gathering, Ending ending) {
        ending.closing = true;
        if (!ending.said && ending.word != null) {
            // Publish while the original listeners still belong to this gathering.
            ending.said = true;
            plainGoodbye(ending.word.session, ending, "too_late");
        }
        for (DialogueSession session : List.copyOf(gathering.members)) {
            // A farewell still being written is dropped here, and its plain goodbye said instead (unsaid).
            service.retire(session, ending.why.reason(), null);
        }
    }

    /**
     * Shows a plain goodbye as the resident's line to the player and those in hearing, on the
     * server thread; it is never remembered. A line that cannot be shown is dropped.
     */
    private void plainGoodbye(DialogueSession session, Ending ending, String cause) {
        String text = ending.why.plain(ending.neighbour);
        Runnable show = () -> {
            boolean heard;
            try {
                var recipients = new java.util.HashSet<>(session.gathering.participants());
                recipients.add(session.target.playerId());
                heard = port.publish(session.target, text, port.listeners(session.target), java.util.Set.copyOf(recipients));
            } catch (RuntimeException | LinkageError ignored) {
                heard = false;
            }
            if (heard) {
                service.transcript.line(session, ending.word, "resident", "plain_goodbye", text);
            }
            line(heard ? "plain" : "none", ending, " cause=" + (heard ? cause : "publication_refused"), session);
        };
        try {
            if (serverThread.getAsBoolean()) {
                show.run();
            } else {
                dispatchMain.accept(show);
            }
        } catch (RuntimeException ignored) {
            line("none", ending, " cause=dispatch_unavailable", session);
        }
    }

    /**
     * One operator line for a goodbye: {@code Resident farewell: said=<own|plain|none> why=<why>
     * [cause=<why the plain one>] actor=<first 8 of the actor id>}, with no word of it.
     */
    private void line(String said, Ending ending, String cause, DialogueSession session) {
        try {
            log.accept("Resident farewell: said=" + said + " why=" + ending.why.name().toLowerCase(java.util.Locale.ROOT)
                    + cause + " actor=" + session.target.actorId().toString().substring(0, 8));
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what the resident says.
        }
    }

    private static DialogueSession facing(Gathering gathering) {
        return gathering.members.stream().filter(member -> gathering.hold.facing(member.target.playerId()))
                .findFirst().orElse(gathering.members.getLast());
    }
}
