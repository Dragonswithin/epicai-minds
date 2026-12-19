package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The conversation around one resident: every player talking with it, the one character binding
 * and hold they share, what has been said among them, and whose line is being answered.
 *
 * <p>more than one player can talk with the same resident. {@link
 * PlayerDialogueService} makes a gathering when the first player's conversation with a resident
 * opens and ends it when the last one leaves; each player in it has a {@link DialogueSession}. A
 * resident has one binding and one hold however many are talking with it, so both live here. It
 * answers one line at a time: the turn being answered is {@link #running}, and the others wait in
 * {@link #waiting} in the order they were said, at most one for each player. The published turns
 * are shared, the newest {@link PlayerDialogueGrounding#MAX_RECENT_TURNS} of them, so each answer
 * is made with what the others have just said in view. Each turn is kept with the participants who
 * were sent both direct lines, and {@link #historyFor} gives a player only the turns they spoke or heard: what one
 * player said to the resident before another came within hearing is no part of that other's
 * conversation, and reaches them, if at all, only as a memory the resident's nature lets it pass
 * on. The turns are transient context, not memory, and are dropped when the gathering ends. Every field is guarded by the service's monitor;
 * nothing here is thread-safe on its own. The counters are in server ticks.
 */
final class Gathering {
    final UUID conversationId = UUID.randomUUID();
    final UUID actorId;
    final Binding binding;
    /** The hold the conversation runs under, facing whoever spoke last. */
    final ConversationHolds.Hold hold;
    /** The players' sessions, in the order they joined. */
    final List<DialogueSession> members = new ArrayList<>();
    private final ArrayDeque<Heard> history = new ArrayDeque<>();
    /** The turn being answered, or null between turns. */
    DialogueSession.Turn running;
    /** Turns said while another was being answered, oldest first. */
    final ArrayDeque<DialogueSession.Turn> waiting = new ArrayDeque<>();
    /** Ticks since the hold was last renewed. */
    int ticksSinceRenewal;
    /** Whether the resident has stopped for this conversation, so a line need not wait for it. */
    boolean settled;
    /** Ticks since the conversation opened, counted once a sweep by {@link ResidentFarewell}. */
    int ageTicks;
    /** How the conversation is ending, once the resident must leave it ({@link ResidentFarewell}); null before. */
    ResidentFarewell.Ending ending;

    Gathering(UUID actorId, Binding binding, ConversationHolds.Hold hold) {
        this.actorId = actorId;
        this.binding = binding;
        this.hold = hold;
    }

    /**
     * Adds a published turn with other participants actually sent both private lines, dropping
     * the oldest beyond the prompt's bound.
     */
    void remember(PublishedDialogue turn, Set<UUID> recipients, boolean barter) {
        history.addLast(new Heard(turn, Set.copyOf(recipients), barter));
        while (history.size() > PlayerDialogueGrounding.MAX_RECENT_TURNS) {
            history.removeFirst();
        }
    }

    /** The published turns this player spoke or heard, oldest first, as an immutable copy. */
    List<PublishedDialogue> historyFor(UUID playerId) {
        return historyFor(playerId, List.of());
    }

    /** Negotiated terms follow their original audience even when they occur in ordinary transcript history. */
    List<PublishedDialogue> historyFor(UUID playerId, List<UUID> listeners) {
        return history.stream().filter(heard -> heard.includes(playerId)
                        && (!heard.barter() || listeners.stream().allMatch(heard::includes)))
                .map(Heard::turn).toList();
    }

    /** One published turn and the players, besides its speaker, who heard it. */
    private record Heard(PublishedDialogue turn, Set<UUID> by, boolean barter) {
        boolean includes(UUID player) {
            return turn.playerId().equals(player) || by.contains(player);
        }
    }

    /** Drops the conversation's turns when its last player has left. */
    void forget() {
        history.clear();
        waiting.clear();
    }
    /** Immutable participant snapshot; the dialogue service monitor is held by callers. */
    java.util.Set<UUID> participants() {
        return members.stream().filter(member -> !member.firstWordUnanswered).map(member -> member.target.playerId()).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
