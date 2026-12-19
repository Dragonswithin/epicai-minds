package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Objects;

/**
 * Decides, once a sweep, whether one player's conversation goes on: the player still there and
 * allowed to talk, the resident still there and within reach, a greeting answered in time, the
 * talk not silent too long; and advances the waits that run on the sweep's clock.
 *
 * <p>{@link PlayerDialogueService#sweep} calls {@link #sweep} for each open session under its own
 * monitor, every {@link PlayerDialogueService#SWEEP_PERIOD_TICKS} server ticks, then renews each
 * gathering through {@link #keep}. This owner holds no state of its own: counters belong to the
 * session or gathering, and ending a conversation is the service's
 * {@link PlayerDialogueService#retire}, with a reason code for its operator line and the line the
 * player is told or none. A player who left
 * or a greeting never answered ends with no line and, for the greeting, nothing remembered. A
 * resident out of reach is waited for while a reply already asked for is still out (it is paid
 * for and may still be heard), while it is keeping the player company on an errand, and for
 * {@link PlayerDialogueService#APPROACH_GRACE_TICKS} after it answered from afar. A turn waiting
 * for the resident to stop is advanced through {@link DialogueTurns#awaitResident}. A failed read
 * of the resident's running request ends nothing.
 */
final class ConversationUpkeep {
    private static final int TICKS_PER_SECOND = 20;
    private final PlayerDialogueService service;
    private final DialogueEvidence evidence;
    private final DialogueTurns turns;
    private final ConversationActions actions;
    private final PlayerDialogueSettings settings;

    ConversationUpkeep(PlayerDialogueService service, DialogueEvidence evidence, DialogueTurns turns,
                       ConversationActions actions, PlayerDialogueSettings settings) {
        this.service = Objects.requireNonNull(service, "service");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.turns = Objects.requireNonNull(turns, "turns");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Renews a gathering or retires it when its resident is gone; the service monitor is held. */
    void keep(Gathering gathering) {
        gathering.ticksSinceRenewal += PlayerDialogueService.SWEEP_PERIOD_TICKS;
        if (gathering.ticksSinceRenewal < ConversationHolds.RENEW_TICKS || gathering.members.isEmpty()) {
            return;
        }
        gathering.ticksSinceRenewal = 0;
        if (evidence.residentGone(gathering.members.getFirst())) {
            for (DialogueSession session : List.copyOf(gathering.members)) {
                service.retire(session, "resident_gone", null);
            }
            return;
        }
        for (DialogueSession session : List.copyOf(gathering.members)) {
            if (session.encounter != null && !session.encounter.current(ConversationHolds.REQUEST_TICKS)) {
                service.retire(session, "encounter_ended", null);
            }
        }
        gathering.hold.renew();
    }

    /** Keeps or ends one session; the service's monitor is held. */
    void sweep(DialogueSession session, boolean residentLeaving) {
        int period = PlayerDialogueService.SWEEP_PERIOD_TICKS;
        String name = session.target.residentName();
        PlayerDialoguePort.Presence presence = evidence.presence(session);
        switch (presence) {
            case PLAYER_GONE -> {
                service.retire(session, "player_left", null);
                return;
            }
            case PLAYER_BARRED -> {
                service.retire(session, "not_permitted", null);
                return;
            }
            case RESIDENT_GONE -> {
                service.retire(session, "resident_gone", null);
                return;
            }
            case OUT_OF_RANGE, RESIDENT_LEFT_RANGE -> {
                if (session.gathering.ending != null || (residentLeaving && !session.hold.brief())) {
                    return; // The resident's departure owns its farewell and closes the gathering.
                }
                // A reply already asked for is waited for: it is paid for, and may still be heard.
                if (session.pending == null && !keepsCompany(session)) {
                    if (session.approachTicks <= 0) {
                        if (presence == PlayerDialoguePort.Presence.RESIDENT_LEFT_RANGE) {
                            service.retire(session, "resident_left_range", null);
                            return;
                        }
                        service.retire(session, "walked_away", "You and " + name + " are too far apart now, so the conversation"
                                + " has ended.");
                        return;
                    }
                    session.approachTicks -= period; // It answered from afar: time to walk over.
                }
            }
            case PRESENT -> session.approachTicks = 0;
            default -> {
                // Unknown: the conversation stays open.
            }
        }
        if (!service.encounterCurrent(session)) { return; }
        if (session.pending != null && session.pending.wait != null) {
            turns.awaitResident(session.pending, period);
            if (!service.isOpen(session)) {
                return; // The resident never came free and the conversation was given up.
            }
        }
        if (session.pending == null && session.firstWordUnanswered) {
            if (!session.hold.keepsInvitation()) {
                service.retire(session, "first_word_hold_lost", null);
                return;
            }
            session.firstWordTicks += period;
            if (session.firstWordTicks >= PlayerDialogueService.FIRST_WORD_TICKS) {
                service.retire(session, "first_word_unanswered", null); // Unanswered: dropped, nothing remembered.
            }
            return;
        }
        boolean silentOpening = session.explicitlyOpened && !session.playerSpoke;
        if (session.pending == null || silentOpening) {
            session.idleTicks += period;
            if (silentOpening && evidence.openingTicks(session) >= PlayerDialogueService.OPENING_IDLE_TICKS) {
                service.retire(session, "opening_silence", null);
                return;
            }
            if (session.playerSpoke && session.idleTicks >= settings.idleTimeoutSeconds() * TICKS_PER_SECOND) {
                service.retire(session, "silence", null);
                return;
            }
        }
        try {
            actions.sweep(session.target, period);
        } catch (RuntimeException failure) {
            // A failed action read ends nothing; the next sweep asks again.
        }
    }

    private boolean keepsCompany(DialogueSession session) {
        try {
            return actions.keepsCompany(session.target);
        } catch (RuntimeException failure) {
            return false;
        }
    }
}
