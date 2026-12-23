package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link PlayerTurnModel}: only a dialogue request whose input is a player's line goes to
 * the player-turn model, a bracketed cue and every other intent go to the ordinary one, each
 * request reaches exactly one model, both report their state in that order, and both are closed. No
 * provider is reached.
 */
final class PlayerTurnModelTest {
    private static LanguageModelRequest request(LanguageModelRequest.Intent intent, String input) {
        return new LanguageModelRequest(UUID.randomUUID(), UUID.randomUUID(), intent, "You are Bob.", "", input, 64, List.of(), false);
    }

    @Test
    void onlyAPlayersOwnSpokenTurnTakesThePlayerTurnModelAndBothAreClosed() {
        List<String> sent = new ArrayList<>();
        List<String> closed = new ArrayList<>();
        LanguageModel ordinary = new LanguageModel() {
            @Override public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest r) { sent.add("ordinary:" + r.input()); return new CompletableFuture<>(); }
            @Override public void close() { closed.add("ordinary"); throw new IllegalStateException("first close failed"); }
        };
        LanguageModel spoken = new LanguageModel() {
            @Override public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest r) { sent.add("spoken:" + r.input()); return new CompletableFuture<>(); }
            @Override public void close() { closed.add("spoken"); }
        };
        PlayerTurnModel model = new PlayerTurnModel(ordinary, spoken);
        var said = request(LanguageModelRequest.Intent.DIALOGUE, "Good morning. Any bread today?");
        var cue = request(LanguageModelRequest.Intent.DIALOGUE, "[A visitor is nearby and looking your way.]");
        var memory = request(LanguageModelRequest.Intent.CONVERSATION_MEMORY, "Good morning.");
        assertTrue(PlayerTurnModel.applies(said));
        assertFalse(PlayerTurnModel.applies(cue));
        assertTrue(PlayerTurnModel.applies(cue.asPrewarm()),
                "a pre-warm writes the cache the player's turn reads, which serves only the model that wrote it");
        assertFalse(PlayerTurnModel.applies(request(LanguageModelRequest.Intent.DIALOGUE, "  [typed in brackets] ")));
        for (LanguageModelRequest.Intent intent : LanguageModelRequest.Intent.values()) {
            assertEquals(intent == LanguageModelRequest.Intent.DIALOGUE, PlayerTurnModel.applies(request(intent, "A plain line.")));
        }
        model.generate(said);
        model.generate(cue);
        model.generate(memory);
        assertEquals(List.of("spoken:Good morning. Any bread today?", "ordinary:[A visitor is nearby and looking your way.]",
                "ordinary:Good morning."), sent);
        assertThrows(IllegalStateException.class, model::close);
        assertEquals(List.of("ordinary", "spoken"), closed);
    }

    @Test
    void itGivesTheOrdinaryModelsStateBeforeThePlayerTurnModels() {
        LanguageModelState ordinary = new LanguageModelState(1, 2, 0, 4, false, Optional.empty(), Optional.empty());
        LanguageModelState spoken = new LanguageModelState(0, 1, 0, 2, false, Optional.empty(), Optional.empty());

        assertEquals(List.of(ordinary, spoken), new PlayerTurnModel(standing(ordinary), standing(spoken)).states());
        assertEquals(List.of(), new DisabledLanguageModel().states(), "no provider, no state");
    }

    private static LanguageModel standing(LanguageModelState state) {
        return new LanguageModel() {
            @Override public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest r) { throw new AssertionError("nothing is sent"); }
            @Override public List<LanguageModelState> states() { return List.of(state); }
            @Override public void close() { }
        };
    }
}
