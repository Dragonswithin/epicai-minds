package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Schedules an explicit switch to another right-clicked resident while a paid reply is pending.
 *
 * <p>{@link PlayerDialogueService} asks this owner under its own monitor before it opens a
 * conversation or takes a line ({@link #turnTo}). A greeting the player never answered is
 * dropped there and then when they turn to another resident, as an unanswered one is, so it never holds a player from the resident
 * they chose: nothing more is asked or remembered, and one still being written runs on unused,
 * charged as it was. In a conversation the player has joined, a switch asked for while a reply to
 * them is still being written ({@link #lineAfterReply}, {@link #clickAfterReply}) waits for it
 * instead of being refused, since the reply is paid for and is still heard; the player is told so
 * once, a later switch replaces an earlier one, and the service makes it once that reply is
 * released ({@link #afterRelease}), on the server thread through the supplied dispatcher; turning
 * back to the first resident before then gives the switch up. Ending
 * the first conversation, and telling the player it has ended, is the service's admission. This
 * owner keeps no state of its own: the waiting switch is the session's
 * {@link DialogueSession#afterReply}.
 */
final class ResidentSwitch {
    private final PlayerDialogueService service;
    private final Consumer<Runnable> dispatchMain;

    ResidentSwitch(PlayerDialogueService service, Consumer<Runnable> dispatchMain) {
        this.service = Objects.requireNonNull(service, "service");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
    }

    /**
     * Settles the player's conversation for a right-click or a line aimed at this resident: a
     * switch still waiting is given up when they turn back to the one they are talking with (the
     * last turn decides: minds-review, 2026-11-15), and a first word they never answered is
     * dropped when they turn to another.
     *
     * @return the session still open for this player, or null when there is none
     */
    DialogueSession turnTo(DialogueSession session, UUID entityId) {
        if (session == null) {
            return null;
        }
        if (session.target.entityId().equals(entityId)) {
            if (session.afterReply != null) {
                session.afterReply.drop().run();
                session.afterReply = null;
            }
            return session;
        }
        if (!session.firstWordUnanswered) {
            return session;
        }
        service.retire(session, "turned_to_another", null);
        return null;
    }

    /** Whether turning to this resident has to wait for a reply to the player still being written. */
    static boolean waits(DialogueSession session, UUID entityId) {
        return session != null && session.pending != null && !session.target.entityId().equals(entityId);
    }

    /**
     * A line aimed at another resident while a reply is written: said once that reply is out.
     *
     * @param say says the line then, and answers with its result
     * @return the line's result, or {@code dialogue_switch_replaced} when a later switch replaces it
     */
    CompletableFuture<DialogueTurnResult> lineAfterReply(DialogueSession session,
                                                         Supplier<CompletableFuture<DialogueTurnResult>> say) {
        CompletableFuture<DialogueTurnResult> later = new CompletableFuture<>();
        wait(session, () -> say.get().whenComplete((result, failure) -> {
            if (failure != null) {
                later.completeExceptionally(failure);
            } else {
                later.complete(result);
            }
        }), () -> later.complete(new DialogueTurnResult(DialogueTurnResult.Status.CANCELLED,
                "dialogue_switch_replaced", java.util.Optional.empty())));
        return later;
    }

    /** A right-click on another resident while a reply is written: opened once that reply is out. */
    void clickAfterReply(DialogueSession session, Runnable open) {
        wait(session, open, () -> { });
    }

    /** Makes the switch a session was waiting for, now that its reply is released; nothing when none waits. */
    void afterRelease(DialogueSession session) {
        DialogueSession.AfterReply after = session.afterReply;
        if (after == null || session.pending != null) {
            return;
        }
        session.afterReply = null;
        try {
            dispatchMain.accept(after.make()); // Once this reply is out, on the server thread.
        } catch (RuntimeException refused) {
            after.drop().run();
        }
    }

    private void wait(DialogueSession session, Runnable make, Runnable drop) {
        if (session.afterReply != null) {
            session.afterReply.drop().run();
        }
        session.afterReply = new DialogueSession.AfterReply(make, drop);
    }
}
