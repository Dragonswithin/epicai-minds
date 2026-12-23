package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Checks what {@link LastAttempts} keeps of a player's tries: the latest, the latest without a reply,
 * and no more players than its bound. The clock is a mock; no service or server takes part.
 */
final class LastAttemptsTest {
    private static final Instant FIRST = Instant.parse("2026-12-01T10:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final LastAttempts attempts = new LastAttempts(clock);
    private final UUID player = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();

    @Test
    void aReplyIsTheLatestTryAndLeavesTheOneThatFailedBeforeItReadable() {
        when(clock.instant()).thenReturn(FIRST, FIRST.plusSeconds(5), FIRST.plusSeconds(9));
        assertTrue(attempts.of(player).isEmpty());

        assertEquals("dialogue_resident_busy", attempts.opening(player, entity, "dialogue_resident_busy"));
        LastAttempts.Attempt refused = new LastAttempts.Attempt(entity, "dialogue_resident_busy", FIRST);
        assertEquals(new LastAttempts.Tries(refused, Optional.of(refused)), attempts.of(player).orElseThrow());

        attempts.opening(player, entity, PlayerDialogueService.OPENED);
        assertEquals(new LastAttempts.Tries(new LastAttempts.Attempt(entity, PlayerDialogueService.OPENED, FIRST.plusSeconds(5)),
                Optional.of(refused)), attempts.of(player).orElseThrow());

        CompletableFuture<DialogueTurnResult> turn = new CompletableFuture<>();
        assertEquals(turn, attempts.line(player, entity, turn));
        assertEquals(PlayerDialogueService.OPENED, attempts.of(player).orElseThrow().latest().code(), "it has not ended yet");
        turn.complete(new DialogueTurnResult(DialogueTurnResult.Status.UNAVAILABLE, "spend_player_rate", Optional.empty()));
        LastAttempts.Attempt capped = new LastAttempts.Attempt(entity, "spend_player_rate", FIRST.plusSeconds(9));
        assertEquals(new LastAttempts.Tries(capped, Optional.of(capped)), attempts.of(player).orElseThrow());
    }

    @Test
    void aTurnThatBreaksIsNotedAsFailedWithoutItsMessage() {
        when(clock.instant()).thenReturn(FIRST);
        attempts.line(player, entity, CompletableFuture.failedFuture(new IllegalStateException("private detail")));

        assertEquals("dialogue_failed", attempts.of(player).orElseThrow().latest().code());
    }

    @Test
    void pastItsBoundThePlayerWhoTriedLongestAgoIsForgotten() {
        when(clock.instant()).thenReturn(FIRST);
        attempts.opening(player, entity, "dialogue_resident_busy");
        UUID second = UUID.randomUUID();
        attempts.opening(second, entity, "dialogue_resident_busy");
        for (int index = 2; index < LastAttempts.PLAYERS; index++) {
            attempts.opening(UUID.randomUUID(), entity, "dialogue_resident_busy");
        }
        attempts.opening(player, entity, "dialogue_resident_busy"); // Tries again, so the second is now the longest ago.
        attempts.opening(UUID.randomUUID(), entity, "dialogue_resident_busy");

        assertTrue(attempts.of(player).isPresent());
        assertTrue(attempts.of(second).isEmpty());
    }
}
