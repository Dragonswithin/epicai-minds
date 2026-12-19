package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.budget.SpendPacing;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * Decides whether the turns of a conversation no memory request has read yet are handed to
 * {@link ConversationMemoryWriter}, and hands them over on the server thread: when a player's part
 * ends ({@link PlayerDialogueService#retire}) and in stretches during a long talk
 * ({@link DialogueTurns}).
 *
 * <p>Nothing is asked at shutdown, where the request would be cut short and charged in full; for an
 * unanswered first word; for turns with no line of the player's in them; for a talk of fewer than
 * {@link #THINNED_MEMORY_TURNS} turns while spend pacing has reached its memory step
 * ({@link SpendPacing#MEMORY}); or, checked again at the moment of asking, for a player who may no
 * longer have anything of theirs sent to a model ({@link PlayerDialoguePort#permitted}). The turns are
 * taken from the session either way, so they are never asked about twice. A failure to post or to
 * remember never keeps a conversation open. It owns no state and runs under
 * {@link PlayerDialogueService}'s monitor.
 */
final class ConversationMemoryHandover {
    /** From pacing's memory step, a talk of fewer turns than this is not remembered. */
    static final int THINNED_MEMORY_TURNS = 3;

    private final ConversationMemoryWriter memories;
    private final PlayerDialoguePort port;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier closed;
    private final ToIntFunction<UUID> pacingStep;

    /**
     * @param closed whether the dialogue service is shutting down
     * @param pacingStep how far spend is stepped down for a player now ({@link PlayerDialogueService#pacingStep})
     */
    ConversationMemoryHandover(ConversationMemoryWriter memories, PlayerDialoguePort port,
            Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, BooleanSupplier closed,
            ToIntFunction<UUID> pacingStep) {
        this.memories = Objects.requireNonNull(memories, "memories");
        this.port = Objects.requireNonNull(port, "port");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.closed = Objects.requireNonNull(closed, "closed");
        this.pacingStep = Objects.requireNonNull(pacingStep, "pacingStep");
    }

    /** Takes the session's unread turns and asks for them to be remembered when that is allowed. */
    void remember(DialogueSession session) {
        List<PublishedDialogue> turns = session.takeUnremembered();
        if (closed.getAsBoolean() || session.firstWordUnanswered || turns.stream().noneMatch(PublishedDialogue::playerSpoke)) {
            return; // A bare click or resident-only batch supplies no player conversation to remember.
        }
        if (turns.size() < THINNED_MEMORY_TURNS && pacingStep.applyAsInt(session.target.playerId()) >= SpendPacing.MEMORY) {
            return; // Pacing thins memory: a talk of a line or two is not worth a request today.
        }
        ConversationMemoryPrompt.Known known = new ConversationMemoryPrompt.Known(session.knownOfPlayer,
                session.opinionOfPlayer, session.knownAs, session.thoughtOfNamed,
                session.heardOfPlayer, session.passedOn(), session.openPromises, session.counts, session.fold,
                session.regard, session.meetingPlaces);
        Runnable ask = () -> {
            try {
                if (port.permitted(session.target.playerId())) {
                    memories.remember(session.target, turns, known);
                }
            } catch (RuntimeException | LinkageError failure) {
                // The conversation has ended whether or not it is remembered.
            }
        };
        try {
            if (serverThread.getAsBoolean()) {
                ask.run();
            } else {
                dispatchMain.accept(ask);
            }
        } catch (RuntimeException failure) {
            // As above: a refused post forgets the conversation, it does not keep it open.
        }
    }
}
