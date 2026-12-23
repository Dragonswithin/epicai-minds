package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.review.ConversationEntry;
import ai.epic.minds.runtime.budget.SpendPacing;
import ai.epic.minds.runtime.ActorMindService;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Owns the open conversations between players and residents: who is in each, whose line is
 * answered next, and when each player's part ends.
 *
 * <p>Whether a line, click or first word may start or continue a conversation, and the setting up of a
 * new one, is {@link ConversationAdmission}'s; what of a finished talk is handed to memory is
 * {@link ConversationMemoryHandover}'s. Admission and every live capture/publication require the server thread. A player is in one
 * conversation at a time, kept as a {@link DialogueSession}; a resident is in one too, kept as a
 * {@link Gathering}, which up to {@code dialogue.max-players-per-resident} players may join (the maintainer,
 * 2026-11-10: more than one player can talk with the same resident). The gathering holds what
 * they share: the one character binding, the one hold, the turns spoken, and the order of
 * answering. A resident answers one line at a time. A line said while another is being answered
 * is shown at once and waits in the gathering, one for each player, and {@link #release} takes
 * up the next when a turn is done, with the resident turned to whoever said it. {@link
 * DialogueTurns} carries each turn from there to its published reply, under this service's
 * monitor. There is no actor creation, movement, or population policy.
 * An unchanged target reuses its session. A player who right-clicks another resident leaves the first conversation before joining the second, without
 * transferring history, and is told the first has ended; while a reply to them is still being
 * written the switch waits for it and is then made ({@link #SWITCHING}); {@link ResidentSwitch}
 * decides both. Explicit {@link #end}, close and confirmed token invalidation also retire sessions;
 * transient capture failures preserve a still-current token for retry. A player who leaves takes
 * only their own part: the conversation goes on for the others, and its hold and binding are
 * released when the last one has gone.
 *
 * <p>A player's right-click or named reply command opens a conversation through {@link #open} with one private confirmation and no
 * model request, unless {@link #cachePrewarm} installed an enabled {@link CachePrewarm}: then the first opening of a session may
 * send one request that only warms the prompt cache for the player's first line, and is never shown or remembered.
 * Their chat may then enter through {@link #chatFocus}, bound to that same session, until it ends.
 * A resident may speak first through {@link #speakFirst} under a confirmed effective hold. This
 * addressed invitation reaches the player privately and shows overhead, keeping the resident waiting for {@link #FIRST_WORD_TICKS}
 * after publication. Only the player's explicit open captures their chat. An unanswered invitation expires
 * without storing a meeting, conversation memory, or opinion of the player.
 * A conversation's {@link ConversationHolds.Hold} starts with its first player and ends with its
 * last, on every retirement path. {@link #sweep()}, which the plugin runs every
 * {@link #SWEEP_PERIOD_TICKS} on the server thread, has {@link ConversationUpkeep} decide for each
 * session whether it goes on; a conversation ends when
 * {@link PlayerDialoguePort#presence} reports the player or resident gone or out of range, or the
 * player no longer allowed to talk, when
 * the resident's binding stops being current, or after {@code dialogue.idle-timeout-seconds}
 * without a player message or reply; a pending turn is never idle. Being out of range ends a
 * conversation only once no turn is pending: a reply already asked for is waited for, since its
 * request is paid for either way and {@link PlayerDialoguePort#publish} still delivers it within
 * hearing, and the next sweep then ends the talk. A conversation is not opened with a resident
 * whose first hold is refused busy ({@link ConversationHolds.Hold#busy}): the turn ends
 * {@code dialogue_resident_busy} before any recall or model request, nor with one whose owner has
 * just ended its talk for a reason of its own ({@link ConversationHolds.Hold#leftFor}), which ends
 * {@code dialogue_resident_left_<reason>}. A first hold granted but not
 * yet in force makes the first turn wait as {@link HoldWait} decides, asked at each sweep; such
 * a turn is then admitted within hearing, and after its reply the
 * player has {@link #APPROACH_GRACE_TICKS} to walk over. A transient unknown presence or
 * unavailable Villagers read ends nothing. The sweep renews the hold every
 * {@link ConversationHolds#RENEW_TICKS} whatever the turn state, and ends a conversation the
 * resident must leave, its whole length run ({@code dialogue.max-talk-minutes}) or its owner ending
 * the hold, with the resident's goodbye first ({@link ResidentFarewell}). A {@link ConversationFarewell}
 * message still gets its reply, and that player's part ends when the reply is published or the
 * turn fails; saying more afterwards opens a new one.
 * Opening a conversation takes {@link PlayerDialoguePort#capture},
 * which needs the resident to see the player. A further line in an open conversation and the
 * recapture after recall take {@link PlayerDialoguePort#captureOpen}, and
 * {@link PlayerDialoguePort#publish} rechecks the exact body, participants and profile immediately
 * before showing a literal reply; none of those needs sight, so a resident who steps out
 * of view still answers.
 * A typed prompt carries whole history to the mind service, which fits it against the same
 * fresh Villagers profile used for generation without clearing session or durable history.
 *
 * <p>{@link TurnKnowledge} selects character memories, village places and the speaker's own sheet
 * for each turn. {@link DialogueTurns} recalls relevant people and {@link ConversationActions}
 * supplies the current owner menu. Only published replies can propose actions. Outstanding errands
 * are swept even after conversation retirement. Item-cost offers require native approval.
 *
 * <p>{@link PlayerDialoguePort#said} shows player input to participants. {@link DialogueEvidence#listeners}
 * captures eligible ears at prompt time. {@link TurnKnowledge} protects confidential material when others
 * are present, and publication rechecks the audience. {@link ReplyGuard} rejects software-like responses.
 * Each gathering keeps the latest {@link PlayerDialogueGrounding#MAX_RECENT_TURNS} published turns
 * for context. Model-authored turns pass to {@link ConversationMemoryWriter}, through
 * {@link ConversationMemoryHandover}, on retirement or when {@link ConversationMemoryWriter#dueFor} is reached. Shutdown, revoked permission and unanswered
 * greetings suppress memory work. The review journal records the delivered speech separately.
 *
 * <p>A monitor serializes short live calls and publication with cancellation, end and close;
 * collaborators must not block. Cancellation may arrive on any thread, touches only owned
 * futures/tokens, and suppresses late publication. This service owns session bindings, not the
 * supplied mind service, memory writer or dispatcher lifecycles. Close releases all sessions once and
 * clears its transient history. The operator journal survives shutdown. Failures expose bounded codes
 * rather than provider exception text: a turn refused by a spend cap ends with that cap's {@code spend_}
 * code before any recall, and a day's or a month's cap ends the player's open conversation so the
 * resident is not kept standing; a rate cap leaves the private conversation open, because the player's
 * line after the wait would otherwise go to public chat; a provider failure ends with the provider's own
 * {@code model_} code. Session retirement is otherwise safe from any thread: the hold owner keeps provider
 * calls on the server thread, and the player notices sent by {@link #sweep()} already run there.
 * {@link LastAttempts} keeps the code each player's latest tries ended with; {@link ReplyDiagnosis} reads
 * it, and this service's books through {@link ConversationAdmission}.
 */
public final class PlayerDialogueService implements AutoCloseable {
    /** Server ticks between {@link #sweep()} calls: conversation ends are noticed within a second. */
    public static final int SWEEP_PERIOD_TICKS = 20;
    /** Ticks a player has to walk over to a resident that answered from where its work took it. */
    static final int APPROACH_GRACE_TICKS = 300;
    /** Ticks a conversation opened by a click stays open with nothing said: one minute. */
    static final int OPENING_IDLE_TICKS = 1_200;
    /** What {@link #open} answers when it opened a conversation or found the player's own already open. */
    public static final String OPENED = "dialogue_opened";
    /** What {@link #speakFirst} answers when the resident's first word is on its way. */
    public static final String SPOKE_FIRST = "dialogue_spoke_first";
    /** {@link #open}'s answer when the player turns to another resident once the reply they await is done. */
    public static final String SWITCHING = "dialogue_switching";
    /** Ticks a first word waits for the player to answer by a gesture: twenty seconds. */
    static final int FIRST_WORD_TICKS = 400;
    private final ActorMindService minds;
    private final PlayerDialoguePort port;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final PlayerDialogueSettings settings;
    private final ConversationMemoryWriter memories;
    private final ConversationHolds holds;
    private final ConversationActions actions;
    private final TurnKnowledge knowledge;
    private final DialogueEvidence evidence;
    final DialogueTranscript transcript = new DialogueTranscript();
    public synchronized void recordConversations(Consumer<ConversationEntry> sink) {
        transcript.sink = Objects.requireNonNull(sink);
    }

    /** The Paper notice has just been sent privately. Record only notices inside an existing conversation. */
    public synchronized void noticeSent(UUID player, String text) {
        DialogueSession session = sessions.get(player);
        if (session != null) {
            transcript.line(session, session.pending, "notice", "system", text);
        }
    }
    private final DialogueTurns turns;
    private final ConversationUpkeep upkeep;
    private final ResidentSwitch switching;
    private final ResidentFarewell farewells;
    /** Also read by {@link ReplyDiagnosis}. */
    final ConversationAdmission admission;
    final LastAttempts attempts;
    private final ConversationMemoryHandover handover;
    private final Consumer<String> log;
    /** Each player's part in a conversation, by player. */
    private final Map<UUID, DialogueSession> sessions = new HashMap<>();
    /** The conversation around each resident being talked with, by actor. */
    private final Map<UUID, Gathering> actors = new HashMap<>();
    private int pendingTurns;
    private boolean closed;
    private EncounterConversations encounters = EncounterConversations.none();

    /** Installs the optional voiced-encounter handoff. Called during server-thread startup before the first click. */
    public synchronized void encounterConversations(EncounterConversations value) {
        encounters = Objects.requireNonNull(value);
    }
    private Consumer<DialogueTarget> silentOpeningEnded = target -> { };
    private CachePrewarm prewarm = new CachePrewarm(CachePrewarmSettings.OFF, Clock.systemUTC(), line -> { });

    /** Installs cache pre-warming on opening a talk. Called during server-thread startup before the first click. */
    public synchronized void cachePrewarm(CachePrewarmSettings value, Clock clock) {
        prewarm = new CachePrewarm(value, clock, log);
    }

    /** @param log receives the {@code Conversation ended:} ({@link #retire}) and {@code Resident farewell:} lines */
    public PlayerDialogueService(ActorMindService minds, PlayerDialoguePort port,
            Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, Clock clock,
            PlayerDialogueSettings settings, ConversationMemoryWriter memories, ConversationHolds holds,
            ConversationActions actions, TurnKnowledge knowledge, Consumer<String> log) {
        this.log = Objects.requireNonNull(log, "log");
        this.knowledge = Objects.requireNonNull(knowledge, "knowledge");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.minds = Objects.requireNonNull(minds, "minds");
        this.port = Objects.requireNonNull(port, "port");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.memories = Objects.requireNonNull(memories, "memories");
        this.holds = Objects.requireNonNull(holds, "holds");
        this.evidence = new DialogueEvidence(minds, port);
        this.turns = new DialogueTurns(this, minds, port, evidence, knowledge, actions, dispatchMain, serverThread, clock);
        this.upkeep = new ConversationUpkeep(this, evidence, turns, actions, settings);
        this.switching = new ResidentSwitch(this, dispatchMain);
        this.farewells = new ResidentFarewell(this, evidence, port, serverThread, dispatchMain,
                settings.maxTalkMinutes(), log);
        this.admission = new ConversationAdmission(this, minds, evidence, holds, settings, sessions, actors,
                () -> encounters, () -> pendingTurns);
        this.attempts = new LastAttempts(clock);
        this.handover = new ConversationMemoryHandover(memories, port, dispatchMain, serverThread,
                () -> closed, this::pacingStep);
    }

    /** Begins a turn for an admitted input. Paper player chat enters only through its explicitly opened focus. */
    CompletableFuture<DialogueTurnResult> say(UUID playerId, UUID entityId, String rawInput) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(entityId, "entityId");
        if (!serverThread.getAsBoolean()) {
            return unavailable("dialogue_server_thread_required");
        }
        var filtered = ai.epic.minds.runtime.text.PlayerText.line(rawInput, PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS);
        if (!filtered.refusal().isEmpty()) {
            return unavailable(filtered.refusal());
        }
        String input = filtered.text();
        synchronized (this) {
            if (closed || !settings.enabled()) {
                return unavailable(closed ? "dialogue_closed" : "dialogue_disabled");
            }
            DialogueSession session = switching.turnTo(sessions.get(playerId), entityId);
            if (session != null && session.firstWordUnanswered) {
                return unavailable("dialogue_not_open");
            }
            if (session != null && session.pending != null && session.pending.firstWord
                    && session.target.entityId().equals(entityId)) {
                // The player spoke before the resident's first word was out: their line goes first, and the
                // first word's request runs on to its end unused, charged as it was.
                finish(session.pending, outcome(DialogueTurnResult.Status.CANCELLED, "dialogue_first_word_overtaken"));
            }
            if (ResidentSwitch.waits(session, entityId)) {
                return switching.lineAfterReply(session, () -> say(playerId, entityId, input));
            }
            if (session != null && session.pending != null) {
                return unavailable("dialogue_turn_pending");
            }
            if (session != null) {
                session.idleTicks = 0;
            }
            if (pendingTurns >= settings.maxPendingTurns()) {
                return unavailable("dialogue_turn_capacity");
            }
            ConversationAdmission.Admission admitted = admission.admit(playerId, entityId, session, false, false, null);
            if (admitted.session() == null) {
                return unavailable(admitted.refusal());
            }
            session = admitted.session();
            if (!encounterCurrent(session)) {
                return unavailable("dialogue_encounter_ended");
            }
            if (evidence.resident(session).isEmpty()) {
                retireIfStale(session);
                return unavailable("dialogue_resident_changed");
            }
            DialogueSession.Turn turn = new DialogueSession.Turn(session, input,
                    ConversationFarewell.isFarewell(input, session.target.residentName()));
            session.pending = turn;
            session.playerSpoke = true;
            pendingTurns++;
            turn.result.whenComplete((ignored, failure) -> {
                finish(turn, outcome(DialogueTurnResult.Status.CANCELLED, "dialogue_cancelled"));
            });
            transcript.line(session, turn, "player", "admitted", input);
            PublishedPlayerMeetings.begin(minds.detached(), session.target.characterId(), turn.id, turn.result);
            try {
                port.said(session.target, input, evidence.listeners(session.target), participants(session),
                        turn.inputRecipients::add);
            } catch (RuntimeException | LinkageError failure) {
                // The line is still answered whether or not anybody was shown it.
            }
            Gathering gathering = session.gathering;
            if (gathering.running == null) {
                run(turn);
            } else {
                gathering.waiting.addLast(turn); // Somebody else's line is being answered: this one is next in turn.
            }
            return turn.result;
        }
    }

    /**
     * Opens a conversation without a line, for a player who explicitly chose the resident. No model is
     * asked. Accepting a published invitation rechecks the same resident's active Villagers hold at
     * the open, even before the next sweep. The player hears whether the resident can listen.
     *
     * @return {@link #OPENED} when a conversation with that resident is now open, the player's
     *     own included; otherwise the reason it is not, as {@link #say} would give it
     */
    public synchronized String open(UUID playerId, UUID entityId) {
        return attempts.opening(playerId, entityId, open(playerId, entityId, null));
    }

    /** Opens the exact named resident within talking distance, including when the resident cannot see the caller. */
    synchronized String openNamed(DialogueTarget named) {
        return attempts.opening(named.playerId(), named.entityId(), open(named.playerId(), named.entityId(), named));
    }

    private String open(UUID playerId, UUID entityId, DialogueTarget named) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(entityId, "entityId");
        if (!serverThread.getAsBoolean()) {
            return "dialogue_server_thread_required";
        }
        if (closed || !settings.enabled()) {
            return closed ? "dialogue_closed" : "dialogue_disabled";
        }
        if (named != null && !named.equals(evidence.capture(playerId, entityId, true))) {
            return "dialogue_target_unavailable";
        }
        DialogueSession session = switching.turnTo(sessions.get(playerId), entityId);
        if (session != null && session.target.entityId().equals(entityId)) {
            if (named != null && !session.target.equals(named)) {
                retire(session, "resident_changed", null);
                return "dialogue_resident_changed";
            }
            if (session.firstWordUnanswered && (!session.target.equals(named != null ? named : evidence.capture(playerId, entityId, false))
                    || evidence.resident(session).isEmpty())) {
                retire(session, "first_word_target_changed", null);
                return "dialogue_target_unavailable";
            }
            if (session.firstWordUnanswered && session.pending == null && !session.hold.keepsInvitation()) {
                retire(session, "first_word_hold_lost", null);
                return "dialogue_resident_busy";
            }
            if (!encounterCurrent(session)) { return "dialogue_encounter_ended"; }
            return clicked(session);
        }
        if (ResidentSwitch.waits(session, entityId)) {
            switching.clickAfterReply(session, named == null ? () -> open(playerId, entityId) : () -> openNamed(named));
            return SWITCHING;
        }
        if (session != null && session.pending != null) {
            return "dialogue_turn_pending";
        }
        ConversationAdmission.Admission admitted = admission.admit(playerId, entityId, session, false, true, named);
        if (admitted.session() == null && !sessions.containsKey(playerId)) {
            leaveEncounter(playerId);
        }
        if (admitted.session() == null) {
            return admitted.refusal();
        }
        return clicked(admitted.session());
    }

    /** Changes chat focus before notifying the clicking player, once per explicitly opened session. */
    private String clicked(DialogueSession session) {
        boolean started = !session.explicitlyOpened;
        session.explicitlyOpened = true;
        session.clickedAtTick = port.currentServerTick();
        session.idleTicks = 0;
        if (session.firstWordUnanswered) {
            answered(session);
        }
        if (started) {
            try {
                if (session.encounter == null) {
                    port.opened(session.target);
                } else {
                    port.opened(session.target, session.encounter.companion(session.target).orElseThrow());
                }
            } catch (RuntimeException | LinkageError unavailable) {
                // A lost display cannot undo a chat focus that has already opened.
            }
            prewarm.opened(session, knowledge, () -> actions.menu(session.target),
                    prompt -> minds.prewarmDialogue(session.binding, prompt));
        }
        return OPENED;
    }

    /**
     * Has the resident speak first to this player, for a reason already decided in code, and keeps
     * it waiting {@link #FIRST_WORD_TICKS} for the player's answer. Nothing happens for a player
     * already in a conversation, a resident already talking with anybody, or one Villagers says is
     * busy. Server thread only.
     *
     * @param stageDirection what the player did, as the prompt is to read it: bracketed, said by nobody
     * @return {@link #SPOKE_FIRST} when the first word's turn is on its way; otherwise why it is not
     */
    public synchronized String speakFirst(UUID playerId, UUID entityId, String stageDirection) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(entityId, "entityId");
        PublishedDialogue.requireText(stageDirection, PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS, "stageDirection");
        if (!serverThread.getAsBoolean()) {
            return "dialogue_server_thread_required";
        }
        if (closed || !settings.enabled()) {
            return closed ? "dialogue_closed" : "dialogue_disabled";
        }
        if (sessions.containsKey(playerId)) {
            return "dialogue_player_talking";
        }
        if (pendingTurns >= settings.maxPendingTurns()) {
            return "dialogue_turn_capacity";
        }
        ConversationAdmission.Admission admitted = admission.admit(playerId, entityId, null, true, false, null);
        if (admitted.session() == null) {
            return admitted.refusal();
        }
        DialogueSession session = admitted.session();
        if (session.gathering.members.size() > 1) {
            retire(session, "actor_in_use", null); // It was already talking with somebody: it does not turn to a stranger.
            return "dialogue_actor_in_use";
        }
        if (evidence.resident(session).isEmpty()) {
            retire(session, "resident_changed", null);
            return "dialogue_resident_changed";
        }
        session.beganWithInvitation = true;
        session.firstWordUnanswered = true;
        unasked(session, stageDirection, false, true);
        return SPOKE_FIRST;
    }

    /**
     * Has the resident say a last word nobody asked for, its own goodbye for the reason the stage
     * direction gives, which ends that player's part once it is out ({@link ResidentFarewell});
     * false when there is no room for the turn.
     */
    boolean farewellNobodyAsked(DialogueSession session, String stageDirection) {
        PublishedDialogue.requireText(stageDirection, PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS, "stageDirection");
        if (pendingTurns >= settings.maxPendingTurns() || session.pending != null) {
            return false;
        }
        unasked(session, stageDirection, true, false);
        return true;
    }

    /** Starts a turn no player's line asked for, its stage direction said by nobody. */
    private void unasked(DialogueSession session, String stageDirection, boolean farewell, boolean firstWord) {
        DialogueSession.Turn turn = new DialogueSession.Turn(session, stageDirection, farewell, firstWord);
        turn.unasked = true;
        session.pending = turn;
        pendingTurns++;
        turn.result.whenComplete((ignored, failure) -> finish(turn, outcome(DialogueTurnResult.Status.CANCELLED,
                "dialogue_cancelled")));
        run(turn); // No player line is shown: the player said nothing.
    }

    /** Makes a first word the start of the player's conversation, held as long as any other. */
    private void answered(DialogueSession session) {
        session.firstWordUnanswered = false;
        session.firstWordTicks = 0;
        session.gathering.hold.lengthen();
    }

    /** Installs the transient first-word quiet interval for an explicitly opened, unanswered conversation. */
    synchronized void onSilentOpeningEnd(Consumer<DialogueTarget> listener) {
        silentOpeningEnded = Objects.requireNonNull(listener);
    }

    /** Whether a resident's first word is still being written for anybody: one is in flight at a time. */
    public synchronized boolean firstWordInFlight() {
        return sessions.values().stream().anyMatch(session -> session.pending != null && session.pending.firstWord
                && !session.pending.finished);
    }

    /** How far spend is stepped down for this player now ({@link SpendPacing}); 0 when it cannot be read. */
    public int pacingStep(UUID playerId) {
        try {
            return minds.pacingStep(Optional.of(Objects.requireNonNull(playerId, "playerId")));
        } catch (RuntimeException failure) {
            return 0;
        }
    }

    /** Whether this player is in a conversation, or has a first word waiting for an answer. */
    public synchronized boolean inConversation(UUID playerId) {
        return sessions.containsKey(Objects.requireNonNull(playerId, "playerId"));
    }

    /** Makes a turn the one its gathering is answering, with the resident turned to whoever said it. */
    private void run(DialogueSession.Turn turn) {
        Gathering gathering = turn.session.gathering;
        gathering.running = turn;
        gathering.hold.turnTo(turn.session.target);
        turns.begin(turn);
    }

    /**
     * The resident body this player is in conversation with, so a further line needs no aim.
     *
     * @return the session target's entity UUID; empty with no open conversation
     */
    public synchronized Optional<UUID> partner(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        DialogueSession session = sessions.get(playerId);
        // An unsolicited invitation does not make the resident the player's conversation partner.
        return session == null || session.firstWordUnanswered ? Optional.empty() : Optional.of(session.target.entityId());
    }

    /** Whether this actor is in a player's conversation now, so nothing else should speak for it. */
    public synchronized boolean talking(UUID actorId) {
        return actors.containsKey(Objects.requireNonNull(actorId, "actorId")) || encounters.containsActor(actorId);
    }

    /** Captures an explicitly opened session without touching Paper. Async chat revalidates this same object at delivery. */
    synchronized Optional<DialogueSession> chatFocus(UUID playerId) {
        DialogueSession session = sessions.get(playerId);
        return !closed && session != null && session.explicitlyOpened ? Optional.of(session) : Optional.empty();
    }

    /** Revalidates and admits a private Paper line under the same lock as session retirement or replacement. */
    synchronized Optional<CompletableFuture<DialogueTurnResult>> sayFromChat(DialogueSession clicked, String text) {
        UUID playerId = clicked.target.playerId();
        if (chatFocus(playerId).orElse(null) != clicked) {
            return Optional.empty();
        }
        return Optional.of(attempts.line(playerId, clicked.target.entityId(), say(playerId, clicked.target.entityId(), text)));
    }

    /** Captures the exact current session; a close/reopen with identical body ids cannot revive its approval. */
    public synchronized BooleanSupplier approvalScope(DialogueTarget expected) {
        DialogueSession original = sessions.get(expected.playerId());
        return () -> {
            synchronized (this) {
                return !closed && serverThread.getAsBoolean() && original != null
                        && sessions.get(expected.playerId()) == original && original.target.equals(expected)
                        && (original.encounter == null || original.encounter.current(0))
                        && expected.equals(evidence.capture(expected.playerId(), expected.entityId(), true))
                        && evidence.resident(original).isPresent();
            }
        };
    }

    /** The currently opted-in recipients of private words, including guests addressing the other original resident. */
    java.util.Set<UUID> participants(DialogueSession speaker) {
        if (speaker.encounter == null) { return speaker.gathering.participants(); }
        return sessions.values().stream().filter(member -> member.explicitlyOpened && member.encounter != null
                && member.encounter.join().encounter().equals(speaker.encounter.join().encounter())
                && member.encounter.current(0)).map(member -> member.target.playerId())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private void leaveEncounter(UUID playerId) {
        encounters.leave(playerId, release -> {
            if (serverThread.getAsBoolean()) { release.run(); }
            else {
                try { dispatchMain.accept(release); }
                catch (RuntimeException unavailable) { /* The bounded original token expires on its own. */ }
            }
        });
    }

    /** Requires a current original group lease before answering or publishing. A finished meeting cannot leak delayed text. */
    boolean encounterCurrent(DialogueSession session) {
        if (session.encounter == null || session.encounter.current(0)) { return true; }
        if (evidence.presence(session) == PlayerDialoguePort.Presence.OUT_OF_RANGE) {
            retire(session, "walked_away", "You and " + session.target.residentName()
                    + " are too far apart now, so the conversation has ended.");
        } else {
            retire(session, "encounter_ended", null);
        }
        return false;
    }

    /** Ends only this player's session as its player has quit; safe for cleanup as well. */
    public void end(UUID playerId) {
        end(playerId, "player_quit");
    }

    /** Ends only this player's session, for the reason its operator line gives. */
    synchronized void end(UUID playerId, String reason) {
        Objects.requireNonNull(playerId, "playerId");
        DialogueSession session = sessions.get(playerId);
        if (session != null) {
            retire(session, reason, null);
        }
    }

    /**
     * Ends conversations the player or resident has left and keeps the rest held.
     * Server-thread only; another caller, or a closed or disabled service, does nothing.
     */
    public synchronized void sweep() {
        if (closed || !settings.enabled() || !serverThread.getAsBoolean()) {
            return;
        }
        for (Gathering gathering : List.copyOf(actors.values())) {
            try {
                var leaving = gathering.hold.leaving();
                if (farewells.fled(gathering, leaving)) {
                    continue;
                }
                for (DialogueSession session : List.copyOf(gathering.members)) {
                    try {
                        upkeep.sweep(session, leaving.isPresent());
                    } catch (RuntimeException unavailable) {
                        // A failed participant read must not interfere with the rest of the gathering.
                    }
                }
                farewells.check(gathering, leaving);
                if (!gathering.members.isEmpty()) {
                    upkeep.keep(gathering);
                }
            } catch (RuntimeException failure) {
                // One hold that could not be renewed must not stop the others.
            }
        }
        try {
            actions.sweepErrands();
        } catch (RuntimeException failure) {
            // An errand's end goes unlogged this time; the next sweep asks again.
        }
    }

    /** Whether this session is still its player's open one. */
    synchronized boolean isOpen(DialogueSession session) {
        return sessions.get(session.target.playerId()) == session;
    }

    /**
     * Retires exactly this player's session once. The conversation it was part of goes on for
     * whoever else is in it, with the resident turned to one of them; when this was its last
     * player the hold is released before the binding. Each leaves one operator line,
     * {@code Conversation ended: reason=<reason> actor=<first 8 of the actor id>}, which holds no
     * player's name and no word of the talk.
     *
     * @param reason a stable code for why: {@code goodbye}, {@code walked_away}, {@code silence},
     *     {@code resident_left_<why>} ({@link ResidentFarewell}) and the others its callers give
     * @param notice what the player is told, or null
     */
    synchronized void retire(DialogueSession session, String reason, String notice) {
        if (!sessions.remove(session.target.playerId(), session)) {
            return;
        }
        try {
            log.accept("Conversation ended: reason=" + reason + " actor=" + session.target.actorId().toString()
                    .substring(0, 8));
        } catch (RuntimeException ignored) {
            // A logger that fails must not keep a conversation open.
        }
        if (session.encounter != null && !"changed_encounter_speaker".equals(reason)) {
            leaveEncounter(session.target.playerId());
        }
        if (session.explicitlyOpened && !session.playerSpoke && !closed) {
            silentOpeningEnded.accept(session.target);
        }
        Gathering gathering = session.gathering;
        gathering.members.remove(session);
        boolean last = gathering.members.isEmpty();
        if (last) {
            actors.remove(gathering.actorId, gathering);
        }
        try {
            actions.ended(session.target);
        } catch (RuntimeException failure) {
            // The session retires whether or not its request could be ended.
        }
        if (last) {
            gathering.hold.release();
        } else if (gathering.hold.facing(session.target.playerId())) {
            gathering.hold.turnTo(gathering.members.getLast().target);
        }
        if (session.pending != null) {
            finish(session.pending, outcome(DialogueTurnResult.Status.CANCELLED, "dialogue_session_ended"));
        }
        remember(session);
        if (last) {
            gathering.forget();
            try { port.ended(session.target, reason); } catch (RuntimeException | LinkageError ignored) {
                // Display cleanup cannot keep a retired gathering or binding alive.
            }
            minds.unbind(gathering.binding);
        }
        if ("walked_away".equals(reason) && notice != null && !session.firstWordUnanswered) {
            try {
                port.notice(session.target.playerId(), notice);
            } catch (RuntimeException | LinkageError ignored) {
                // The conversation has already ended whether or not the player was told.
            }
        }
        if ((session.explicitlyOpened || session.playerSpoke) && !session.firstWordUnanswered
                && !SILENT_ENDINGS.contains(reason)) {
            try {
                port.chatEnded(session.target);
            } catch (RuntimeException | LinkageError ignored) {
                // The conversation has already ended whether or not the player was told.
            }
        }
    }

    /**
     * Endings the player needs no "chat ended" sign for: they left or quit the server, the server is
     * stopping, or they turned to another resident or speaker, which opens a new talk at once.
     */
    private static final Set<String> SILENT_ENDINGS = Set.of(
            "player_left", "player_quit", "shutdown", "turned_to_another", "changed_encounter_speaker");

    /** Releases session tokens and owned work without closing the shared mind or memory owners. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        RuntimeException cleanupFailure = null;
        for (UUID player : List.copyOf(sessions.keySet())) {
            try {
                end(player, "shutdown");
            } catch (RuntimeException failure) {
                if (cleanupFailure == null) {
                    cleanupFailure = failure;
                } else if (cleanupFailure != failure) {
                    cleanupFailure.addSuppressed(failure);
                }
            }
        }
        if (cleanupFailure != null) {
            throw cleanupFailure;
        }
    }

    /** Hands this session's unread turns to its memory owner ({@link ConversationMemoryHandover}). */
    void remember(DialogueSession session) {
        handover.remember(session);
    }

    /** Why a farewell turn that was published ended its player's part ({@link ResidentFarewell#spoken}). */
    String farewellSpoken(DialogueSession.Turn turn) {
        return farewells.spoken(turn);
    }

    /** Ends the conversation for everyone in it once its resident's binding is no longer current. */
    void retireIfStale(DialogueSession session) {
        if (!minds.isCurrent(session.binding)) {
            for (DialogueSession member : List.copyOf(session.gathering.members)) {
                retire(member, "resident_changed", null);
            }
            retire(session, "resident_changed", null);
        }
    }

    /** Whether a turn may still go on: its conversation is open and nothing has ended or replaced it. */
    boolean active(DialogueSession.Turn turn) {
        return !closed && !turn.finished && turn.session.pending == turn
                && sessions.get(turn.session.target.playerId()) == turn.session && !turn.result.isDone();
    }

    /** Ends a turn with this outcome once, cancelling the stage it owns; a farewell that fails still ends its player's part. */
    synchronized void finish(DialogueSession.Turn turn, DialogueTurnResult result) {
        if (turn.finished) {
            return;
        }
        transcript.line(turn.session, turn, "unpublished", result.reason(), null);
        CompletableFuture<?> owned = turn.owned;
        release(turn);
        if (owned != null) {
            try {
                owned.cancel(true);
            } catch (RuntimeException ignored) {
                // Token retirement still suppresses late work from a provider refusing cancellation.
            }
        }
        turn.result.complete(result);
        if (turn.farewell) {
            retire(turn.session, farewells.unsaid(turn), null);
        } else if (turn.firstWord && turn.session.firstWordUnanswered) {
            retire(turn.session, "first_word_unpublished", null);
        }
    }

    /**
     * Marks a turn done and lets its player speak again, making the switch to another resident they
     * asked for while it was written. When it was the one its conversation was answering, the next
     * line that is still waiting, whoever said it, is taken up.
     */
    void release(DialogueSession.Turn turn) {
        turn.finished = true;
        if (turn.session.pending == turn) {
            turn.session.pending = null;
            pendingTurns--;
        }
        switching.afterRelease(turn.session);
        turn.owned = null;
        Gathering gathering = turn.session.gathering;
        gathering.waiting.remove(turn);
        if (gathering.running != turn) {
            return;
        }
        gathering.running = null;
        for (DialogueSession.Turn next = gathering.waiting.pollFirst(); next != null; next = gathering.waiting.pollFirst()) {
            if (active(next)) {
                run(next);
                return;
            }
        }
    }

    private static CompletableFuture<DialogueTurnResult> unavailable(String reason) {
        return CompletableFuture.completedFuture(outcome(DialogueTurnResult.Status.UNAVAILABLE, reason));
    }

    private static DialogueTurnResult outcome(DialogueTurnResult.Status status, String reason) {
        return new DialogueTurnResult(status, reason, Optional.empty());
    }
}
