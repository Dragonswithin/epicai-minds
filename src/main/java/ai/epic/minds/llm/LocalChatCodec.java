package ai.epic.minds.llm;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * Encodes proposal-only llama.cpp chat requests and validates correlated structured completions.
 *
 * <p>This stateless codec performs no HTTP, model execution, actor access, publication, or memory
 * writes. The transport owns endpoint policy, timeouts, cancellation, and response byte limits.
 * {@link ProposalOutput} owns the system text, source layout and reply validation. Requests
 * disable streaming, reasoning, and thinking and use llama.cpp's {@code json_object.schema}
 * response constraint without executable tools. History turns go out as user and assistant
 * messages between the system text and the current turn. A dialogue's setting
 * ({@link LanguageModelRequest#setting}) heads the first user message, ahead of the history, as its
 * own {@code {"context": ...}} line: llama.cpp reuses the KV cache of a slot's longest matching
 * prompt prefix, and the setting is the same for every turn of a talk, so it stays inside that
 * prefix instead of being read again in each turn.
 *
 * <p>Replies must name the exact configured model and contain one finished assistant choice.
 * {@link StrictJson} parses both JSON layers. Decoding additionally caps the envelope at
 * 1,048,576 Java UTF-16 code units. Separate reasoning content is discarded. Invalid responses
 * return only a stable unavailable reason, never response data. HTTP 429 alone is labelled remote
 * busy; generic 503 includes admission startup/RAM faults and remains an HTTP failure so consumers
 * cannot turn those faults into busy-only speech.
 *
 * <p>A cache pre-warm ({@link LanguageModelRequest#prewarm}) is the turn's own request with
 * {@code max_tokens} 1: llama.cpp keeps the prompt's KV cache in the slot that read it and sends the
 * next request with the longest common prefix to that slot. Any reply to it is
 * {@code model_cache_prewarmed} and is never read.
 */
public final class LocalChatCodec implements ChatProtocol {
    public static final int MAX_RESPONSE_CHARACTERS = 1_048_576;
    private static final String INVALID_RESPONSE = "model_invalid_response";
    private static final Gson JSON = new Gson();
    private final String modelId;
    private final int dialogueTokens;
    private final int summaryTokens;

    LocalChatCodec(String modelId, int dialogueTokens, int summaryTokens) {
        this.modelId = Objects.requireNonNull(modelId, "modelId");
        this.dialogueTokens = dialogueTokens;
        this.summaryTokens = summaryTokens;
    }

    @Override
    public String encode(LanguageModelRequest request) {
        return encode(request, modelId, request.intent() == LanguageModelRequest.Intent.MEMORY_SUMMARY
                ? summaryTokens : dialogueTokens);
    }

    @Override
    public LanguageModelResult decode(LanguageModelRequest request, ChatTransport.Response response) {
        if (response.statusCode() != 200) {
            String reason = switch (response.statusCode()) {
                case 401, 403 -> "model_authentication_failed";
                case 429 -> "model_busy";
                default -> "model_http_error";
            };
            return LanguageModelResult.unavailable(request, reason);
        }
        if (request.prewarm()) {
            return LanguageModelResult.unavailable(request, LanguageModelResult.PREWARMED); // The slot has read the prompt; nothing else is wanted.
        }
        if (response.contentType() == null || !response.contentType().split(";", 2)[0].strip()
                .equalsIgnoreCase("application/json")) {
            return LanguageModelResult.unavailable(request, INVALID_RESPONSE);
        }
        return decode(request, modelId, response.body());
    }

    /** Builds a nonstreaming request; invalid caller configuration is rejected before transport. */
    public static String encode(LanguageModelRequest request, String modelId, int outputTokenLimit) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(modelId, "modelId");
        if (modelId.isBlank() || outputTokenLimit < 1) {
            throw new IllegalArgumentException("Invalid local model identifier or output token limit.");
        }
        StrictJson.requireUnicode(modelId);
        ProposalOutput.requireUnicode(request);
        int characterLimit = ProposalOutput.characterLimit(request);
        JsonObject body = new JsonObject();
        body.addProperty("model", modelId);
        body.addProperty("stream", false);
        // A pre-warm needs the prompt read into a slot, not a reply.
        body.addProperty("max_tokens", request.prewarm() ? 1 : Math.min(request.maxOutputTokens(), outputTokenLimit));
        body.addProperty("reasoning_effort", "none");
        JsonObject template = new JsonObject();
        template.addProperty("enable_thinking", false);
        body.add("chat_template_kwargs", template);

        JsonObject schema = ProposalOutput.schema(request);
        // Only a one-line reply has a top-level "text"; a sheet, recollection or exchange has its own shape.
        JsonObject textSchema = schema.getAsJsonObject("properties").getAsJsonObject("text");
        if (textSchema != null) {
            textSchema.addProperty("minLength", 1);
            textSchema.addProperty("maxLength", characterLimit);
        }
        if (request.intent() == LanguageModelRequest.Intent.DIALOGUE) {
            schema.getAsJsonObject("properties").getAsJsonObject("detail").addProperty("maxLength", characterLimit);
        }
        JsonObject format = new JsonObject();
        format.addProperty("type", "json_object");
        format.add("schema", schema);
        body.add("response_format", format);

        JsonArray messages = new JsonArray();
        messages.add(message("system", ProposalOutput.systemText(request)));
        // The setting is the same for every turn: ahead of the history it stays in the slot's cached prefix.
        String setting = request.setting().isEmpty() ? "" : ProposalOutput.settingJson(request) + "\n";
        for (int index = 0; index < request.history().size(); index++) {
            LanguageModelRequest.Turn turn = request.history().get(index);
            messages.add(message(turn.speaker() == LanguageModelRequest.Speaker.PLAYER ? "user" : "assistant",
                    (index == 0 ? setting : "") + turn.content()));
        }
        messages.add(message("user", (request.history().isEmpty() ? setting : "")
                + ProposalOutput.sourceJson(request, false)));
        body.add("messages", messages);
        return JSON.toJson(body);
    }

    /** Validates both JSON layers and returns no provider text on any protocol failure. */
    public static LanguageModelResult decode(
            LanguageModelRequest request, String expectedModel, String responseJson
    ) {
        Objects.requireNonNull(request, "request");
        try {
            if (expectedModel == null || expectedModel.isBlank() || responseJson == null
                    || responseJson.length() > MAX_RESPONSE_CHARACTERS) {
                throw new IllegalArgumentException("Invalid response envelope.");
            }
            JsonObject response = StrictJson.object(StrictJson.parse(responseJson));
            rejectExecutableFields(response);
            if (!expectedModel.equals(StrictJson.string(response.get("model")))) {
                throw new IllegalArgumentException("Unexpected model.");
            }
            JsonElement choicesElement = response.get("choices");
            if (choicesElement == null || !choicesElement.isJsonArray()
                    || choicesElement.getAsJsonArray().size() != 1) {
                throw new IllegalArgumentException("Expected one choice.");
            }
            JsonObject choice = StrictJson.object(choicesElement.getAsJsonArray().get(0));
            rejectExecutableFields(choice);
            JsonElement index = choice.get("index");
            if (index == null || !index.isJsonPrimitive() || !index.getAsJsonPrimitive().isNumber()
                    || index.getAsBigDecimal().compareTo(BigDecimal.ZERO) != 0
                    || !"stop".equals(StrictJson.string(choice.get("finish_reason")))) {
                throw new IllegalArgumentException("Unfinished or unexpected choice.");
            }
            JsonObject message = StrictJson.object(choice.get("message"));
            rejectExecutableFields(message);
            if (!"assistant".equals(StrictJson.string(message.get("role")))) {
                throw new IllegalArgumentException("Unexpected role.");
            }
            JsonElement reasoning = message.get("reasoning_content");
            if (reasoning != null && !reasoning.isJsonNull()) {
                StrictJson.string(reasoning);
            }
            ProposalOutput.Reply reply = ProposalOutput.validatedReply(request, StrictJson.string(message.get("content")));
            return LanguageModelResult.completed(request, reply.text(), reply.action());
        } catch (IOException | RuntimeException failure) {
            return LanguageModelResult.unavailable(request, INVALID_RESPONSE);
        }
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    private static void rejectExecutableFields(JsonObject object) {
        if (object.has("tool_calls") || object.has("function_call") || object.has("refusal")) {
            throw new IllegalArgumentException("Unsupported assistant payload.");
        }
    }
}
