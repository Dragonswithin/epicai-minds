package ai.epic.minds.llm;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * Sends a player's own spoken turn to one model and every other request to another (the maintainer,
 * 2026-11-22, asked which model the test server's residents should use after a paid comparison: "Sonnet for
 * player turns only").
 *
 * <p>{@link #applies} is the one rule: a {@link LanguageModelRequest.Intent#DIALOGUE} request whose
 * input is a line a player said. A resident's first word and its unasked goodbye are dialogue too,
 * but their input is a bracketed cue written by code, such as {@code [A visitor is nearby and
 * looking your way.]}, so they stay with the ordinary model, as do memory, sheets, village talk and
 * naming. A player who types a line that begins and ends with square brackets is answered by the
 * ordinary model, which costs less and harms nothing. A cache pre-warm
 * ({@link LanguageModelRequest#prewarm}) takes the player-turn model too, whatever its input: it
 * writes the cache the player's first turn reads, and a cache serves only the model that wrote it.
 * The spend ledger prices a request by the
 * same rule ({@code InferenceBudget.pricedBy}), so the two can never disagree about which model a
 * request was charged for.
 *
 * <p>This owner starts no work of its own: it forwards each submission to exactly one of the two
 * models, which keep their own admission limits and transports, and closes both. Neither model is a
 * fallback for the other; a failure of the chosen one is returned as it is.
 */
public final class PlayerTurnModel implements LanguageModel {
    private final LanguageModel ordinary;
    private final LanguageModel playerTurn;

    /**
     * @param ordinary the model for every request no player's line asks for directly
     * @param playerTurn the model for a player's own spoken turn
     */
    public PlayerTurnModel(LanguageModel ordinary, LanguageModel playerTurn) {
        this.ordinary = Objects.requireNonNull(ordinary, "ordinary");
        this.playerTurn = Objects.requireNonNull(playerTurn, "playerTurn");
    }

    /** Whether the request answers a line a player said, and so takes the player-turn model and its price. */
    public static boolean applies(LanguageModelRequest request) {
        if (request.intent() != LanguageModelRequest.Intent.DIALOGUE) {
            return false;
        }
        if (request.prewarm()) {
            return true;
        }
        String input = request.input().strip();
        return !(input.startsWith("[") && input.endsWith("]"));
    }

    @Override
    public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest request) {
        return (applies(request) ? playerTurn : ordinary).generate(request);
    }

    /** The ordinary model's state, then the player-turn model's. */
    @Override
    public List<LanguageModelState> states() {
        return Stream.concat(ordinary.states().stream(), playerTurn.states().stream()).toList();
    }

    /** Closes both models; the player-turn model is closed even when closing the ordinary one fails. */
    @Override
    public void close() {
        try {
            ordinary.close();
        } finally {
            playerTurn.close();
        }
    }
}
