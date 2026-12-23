package ai.epic.minds.runtime.dialogue;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Remembers how each player's latest tries to talk with a resident ended, so that somebody can ask
 * afterwards why no reply came.
 *
 * <p>{@link PlayerDialogueService} notes every right-click, named reply and chat line of a player
 * here with the stable code it ended with; {@link ReplyDiagnosis} reads it. A resident's own first
 * word is no try of the player's and is not noted. It keeps the latest try and the latest that
 * brought no reply, for the {@link #PLAYERS} players who tried last, in memory only: a restart
 * forgets them. It holds ids, codes and times, never a word anybody said. Safe from any thread.
 */
public final class LastAttempts {
    /** Most players remembered; past that the one who tried longest ago is forgotten. */
    static final int PLAYERS = 256;
    private static final String FAILED = "dialogue_failed";
    private final Clock clock;
    /** By player, the one who tried longest ago first. */
    private final Map<UUID, Tries> tries = new LinkedHashMap<>();

    LastAttempts(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * One try.
     *
     * @param entityId the resident's body it was meant for
     * @param code how it ended, such as {@code dialogue_published} or {@code spend_player_rate}
     */
    public record Attempt(UUID entityId, String code, Instant at) {
    }

    /**
     * What is remembered of one player.
     *
     * @param latest the newest try, whatever became of it
     * @param unanswered the newest try that brought neither an open conversation nor a reply
     */
    public record Tries(Attempt latest, Optional<Attempt> unanswered) {
    }

    /** Notes how opening a conversation ended and hands the code back. */
    String opening(UUID playerId, UUID entityId, String code) {
        note(playerId, entityId, code, PlayerDialogueService.OPENED.equals(code) || PlayerDialogueService.SWITCHING.equals(code));
        return code;
    }

    /** Notes how a line's turn ends, once it does, and hands the turn back. */
    CompletableFuture<DialogueTurnResult> line(UUID playerId, UUID entityId, CompletableFuture<DialogueTurnResult> turn) {
        turn.whenComplete((result, failure) -> note(playerId, entityId, result == null ? FAILED : result.reason(),
                result != null && result.status() == DialogueTurnResult.Status.PUBLISHED));
        return turn;
    }

    private synchronized void note(UUID playerId, UUID entityId, String code, boolean answered) {
        Attempt attempt = new Attempt(entityId, code, clock.instant());
        Tries before = tries.remove(playerId); // Put back at the end: the map runs from the longest ago.
        tries.put(playerId, new Tries(attempt, answered ? before == null ? Optional.empty() : before.unanswered()
                : Optional.of(attempt)));
        if (tries.size() > PLAYERS) {
            tries.remove(tries.keySet().iterator().next());
        }
    }

    /** What is remembered of this player's tries; empty for one who has made none since the start. */
    synchronized Optional<Tries> of(UUID playerId) {
        return Optional.ofNullable(tries.get(playerId));
    }
}
