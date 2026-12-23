package ai.epic.minds.tools;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.ChatProviderSettings;
import ai.epic.minds.llm.LanguageModelState;
import ai.epic.minds.memory.MemoryStorageState;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.LanguageModelSettings;
import ai.epic.minds.runtime.dialogue.PlayerDialogueSettings;
import ai.epic.minds.runtime.dialogue.ReplyCodes;
import ai.epic.minds.runtime.dialogue.ReplyDiagnosis;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Words the {@code status} answer: whether the plugin is ready, whether residents are known and may
 * talk, and how the provider, the request queue and the memory database stand.
 *
 * <p>It reads {@link ActorMindService.State}, {@link ReplyDiagnosis.Talks}, Villagers' roster and the
 * settings parsed on enable; no provider and no database is asked, so how those stand is what this
 * process saw at its own last request and operation. Of a
 * provider's settings it names the mode and the model, never a key, a key file or an address. Pure.
 */
final class StatusAnswer {
    private StatusAnswer() {
    }

    /** The answer before the memory database is open, when no service exists yet. */
    static Map<String, Object> starting(String version, PlayerDialogueSettings dialogue, LanguageModelSettings inference) {
        return ToolJson.object(
                "version", version,
                "state", "starting",
                "dialogue", ToolJson.object("enabled", dialogue.enabled()),
                "inference", inference(inference, List.of()),
                "database", ToolJson.object("open", false, "note", "The memory database is still being opened. If that fails, "
                        + "the plugin is disabled and no longer answers here; the server log then says why."));
    }

    /** @param roster every resident Villagers has recorded, or why it names none */
    static Map<String, Object> ready(String version, PlayerDialogueSettings dialogue, LanguageModelSettings inference,
                                     ReplyDiagnosis.Talks talks, ActorMindService.State state, ApiResult<? extends List<?>> roster,
                                     Instant now) {
        return ToolJson.object(
                "version", version,
                "state", state.closed() ? "stopping" : "ready",
                "dialogue", ToolJson.object(
                        "enabled", dialogue.enabled(),
                        "openConversations", talks.open(),
                        "maxConversations", dialogue.maxSessions(),
                        "pendingLines", talks.pendingTurns(),
                        "maxPendingLines", dialogue.maxPendingTurns()),
                "residents", roster.succeeded() ? ToolJson.object("recorded", roster.value().orElseThrow().size())
                        : ToolJson.object("recorded", null, "note", "EpicAI-Villagers names no residents now ("
                                + roster.code() + "), so nobody can be talked with."),
                "inference", inference(inference, state.models()),
                "requests", ToolJson.object(
                        "pending", state.pendingRequests(),
                        "maxPending", state.maxPendingRequests()),
                "database", database(state.storage(), now));
    }

    /** @param states each configured model's state in the order of the settings; empty before the service exists */
    private static Map<String, Object> inference(LanguageModelSettings settings, List<LanguageModelState> states) {
        List<String> names = Stream.concat(settings.provider().stream(), settings.playerTurnProvider().stream())
                .map(ChatProviderSettings::modelId).toList();
        List<Map<String, Object>> models = new ArrayList<>();
        for (int index = 0; index < names.size(); index++) {
            Map<String, Object> model = ToolJson.object("model", names.get(index),
                    "usedFor", names.size() == 1 ? "every request" : index == 0 ? "everything but players' own lines"
                            : "players' own lines");
            if (index < states.size()) {
                model.putAll(provider(states.get(index)));
            }
            models.add(model);
        }
        Map<String, Object> answer = ToolJson.object(
                "enabled", settings.provider().isPresent(),
                "mode", settings.provider().map(ChatProviderSettings::label).orElse("disabled"),
                "models", models);
        if (names.isEmpty()) {
            answer.put("note", "No provider is selected (inference.mode), so residents cannot reply.");
        }
        if (settings.smokeRunId().isPresent()) {
            answer.put("testAllowance", "inference.claude.smoke-run-id is set: one paid request in all is allowed, and every "
                    + "later one is refused.");
        }
        return answer;
    }

    private static Map<String, Object> provider(LanguageModelState state) {
        return ToolJson.object(
                "closed", state.closed(),
                "running", state.running(),
                "maxRunning", state.maxConcurrent(),
                "waiting", state.waiting(),
                "maxWaiting", state.queueCapacity(),
                "failing", state.failing(),
                "lastFailure", state.lastFailure().map(failure -> {
                    ReplyCodes.Meaning meaning = ReplyCodes.of(failure.code());
                    return ToolJson.object("code", failure.code(), "ageSeconds", failure.since().toSeconds(),
                            "meaning", meaning.meaning(), "remedy", meaning.remedy());
                }).orElse(null),
                "lastReplyAgeSeconds", state.sinceLastAnswer().map(age -> age.toSeconds()).orElse(null));
    }

    private static Map<String, Object> database(MemoryStorageState storage, Instant now) {
        return ToolJson.object(
                "open", !storage.closed(),
                "failing", storage.failing(),
                "lastFailure", storage.lastFailure().map(failure -> ToolJson.object("kind", failure.kind(),
                        "at", ToolTimes.utc(failure.at()), "ageSeconds", ToolTimes.ageSeconds(failure.at(), now))).orElse(null),
                "lastSuccessAt", ToolTimes.utc(storage.lastSuccessAt()),
                "lastSuccessAgeSeconds", ToolTimes.ageSeconds(storage.lastSuccessAt(), now),
                "pendingOperations", storage.pending(),
                "maxPendingOperations", storage.capacity(),
                "note", "As the plugin's own last operation left it; this answer does not contact the database.");
    }
}
