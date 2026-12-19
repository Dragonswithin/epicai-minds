package ai.epic.minds.llm;

import ai.epic.minds.memory.PersonaSheet;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;

/**
 * Encodes proposal-only Claude Messages API requests and validates their structured replies.
 *
 * <p>This stateless codec performs no HTTP, actor access, publication or memory writes. Requests
 * are nonstreaming with {@code output_config.format} constraining the reply to
 * {@link ProposalOutput}'s object, and declare no tools. The request's history turns go out as
 * alternating user and assistant messages before the current turn. The schema omits length
 * keywords because the API rejects them; {@link ProposalOutput#validatedText} enforces length
 * here. By default {@code thinking} is omitted, so the model runs adaptive thinking and
 * {@code output_config.effort} sets its depth; with {@link ClaudeSettings.Thinking#DISABLED} the
 * request turns it off, which only some models accept. Thinking is discarded and never
 * substituted for a missing reply.
 *
 * <p>With {@link ClaudeSettings#promptCaching} a dialogue request marks up to three read points
 * for Claude's five-minute prompt cache: the end of the system text (the resident's role and the
 * reply format, the same for every turn of a talk); the request's setting, when it has one, sent
 * as its own {@code {"context": ...}} block at the head of the first message instead of at the head
 * of the turn's context, since its caller vouches it is the same for every turn and every player
 * of the talk; and the end of the history (the talk so far, which the next turn repeats). The
 * turn's own context, after them, is never marked, since it changes every turn. A setting that
 * does change is still correct, and only costs the history a new cache write. Other intents are
 * made once and would only pay the write premium, so they mark nothing. Without caching the
 * setting heads the turn's context, as with the local provider. Cache writes and reads come back
 * in {@code usage} and are charged at their own prices.
 *
 * <p>A cache pre-warm ({@link LanguageModelRequest#prewarm}) is encoded like the turn it warms, with
 * {@code max_tokens} 1: the API refuses 0 beside {@code output_config.format}, and a request without
 * that format would not share the turn's cached prefix. It is refused without prompt caching, where
 * it could only be paid for. Its reply is never read: any 200 but a refusal is
 * {@code model_cache_prewarmed}, carrying the usage that was billed.
 *
 * <p>{@code max_tokens} is the configured per-intent ceiling rather than the caller's budget,
 * because thinking counts against it: a caller's visible-text budget would truncate replies.
 * With refusal fallback on, the response may name another model and carry a {@code fallback}
 * block, so the {@code model} field is not compared to the configured model.
 *
 * <p>Failure reasons are stable and contain no response data; a character sheet refused by one of
 * its bounds is {@code model_sheet_<part>_<check>} ({@link PersonaSheet.Rejected#code}), naming the
 * part and the check only, and any other invalid reply {@code model_invalid_response}. 429 and 529 are the API's explicit
 * overload signals and report {@code model_busy}, which consumers may answer with canned waiting
 * speech. There is no retry: the deadline belongs to a player waiting in conversation.
 *
 * <p>Every HTTP 200 result carries the reply's {@code usage} as {@link ModelUsage}, whatever its
 * outcome: a refused, truncated or invalid reply was still generated and billed. A 200 whose usage
 * cannot be read is {@link ModelUsage#unknown()}. Other statuses ran no model and carry
 * {@link ModelUsage#NONE}.
 */
final class ClaudeMessagesCodec implements ChatProtocol {
    private static final String INVALID_RESPONSE = "model_invalid_response";
    /** The reason's prefix for a character sheet refused by a bound, before {@link PersonaSheet.Rejected#code}. */
    static final String SHEET_REJECTED = "model_sheet_";
    private static final Gson JSON = new Gson();
    private final ClaudeSettings settings;

    ClaudeMessagesCodec(ClaudeSettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    @Override
    public String encode(LanguageModelRequest request) {
        Objects.requireNonNull(request, "request");
        ProposalOutput.requireUnicode(request);
        JsonObject body = new JsonObject();
        body.addProperty("model", settings.modelId());
        boolean cached = settings.promptCaching() && request.intent() == LanguageModelRequest.Intent.DIALOGUE;
        if (request.prewarm() && !cached) {
            throw new IllegalArgumentException("A cache pre-warm needs prompt caching.");
        }
        // One token: the cache is written once the response starts, and nothing of the reply is used.
        body.addProperty("max_tokens", request.prewarm() ? 1 : settings.maxOutputTokens(request.intent()));
        if (cached) {
            // The role text and reply format are the same for every turn of one resident's talk: a cache read point.
            JsonArray system = new JsonArray();
            system.add(cachedText(ProposalOutput.systemText(request)));
            body.add("system", system);
        } else {
            body.addProperty("system", ProposalOutput.systemText(request));
        }
        if (settings.refusalFallback()) {
            body.addProperty("fallbacks", "default");
        }
        JsonObject format = new JsonObject();
        format.addProperty("type", "json_schema");
        format.add("schema", ProposalOutput.schema(request));
        JsonObject outputConfig = new JsonObject();
        outputConfig.addProperty("effort", settings.effort().wireValue());
        outputConfig.add("format", format);
        body.add("output_config", outputConfig);
        if (settings.thinking() == ClaudeSettings.Thinking.DISABLED) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            body.add("thinking", thinking);
        }
        // A setting is the same for every turn of the talk: sent once at its head, it is part of the cached prefix.
        boolean separate = cached && !request.setting().isEmpty();
        JsonArray messages = new JsonArray();
        int turns = request.history().size() + 1;
        for (int index = 0; index < turns; index++) {
            boolean current = index == request.history().size();
            LanguageModelRequest.Turn turn = current ? null : request.history().get(index);
            String role = current || turn.speaker() == LanguageModelRequest.Speaker.PLAYER ? "user" : "assistant";
            String text = current ? ProposalOutput.sourceJson(request, !separate) : turn.content();
            // The talk so far is the next turn's prefix too; the turn's own context after it changes every time.
            boolean marked = cached && index == request.history().size() - 1;
            if (!(separate && index == 0) && !marked) {
                messages.add(message(role, text));
                continue;
            }
            JsonArray content = new JsonArray();
            if (separate && index == 0) {
                content.add(cachedText(ProposalOutput.settingJson(request)));
            }
            content.add(marked ? cachedText(text) : text(text));
            JsonObject message = new JsonObject();
            message.addProperty("role", role);
            message.add("content", content);
            messages.add(message);
        }
        body.add("messages", messages);
        return JSON.toJson(body);
    }

    private static JsonObject text(String text) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        return block;
    }

    /** A text block marked as the end of a prefix for the five-minute prompt cache. */
    private static JsonObject cachedText(String text) {
        JsonObject block = text(text);
        JsonObject cache = new JsonObject();
        cache.addProperty("type", "ephemeral");
        block.add("cache_control", cache);
        return block;
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    @Override
    public LanguageModelResult decode(LanguageModelRequest request, ChatTransport.Response response) {
        Objects.requireNonNull(request, "request");
        if (response.statusCode() != 200) {
            return LanguageModelResult.unavailable(request, failureReason(response));
        }
        ModelUsage usage = ModelUsage.unknown();
        try {
            if (!response.contentType().split(";", 2)[0].strip().equalsIgnoreCase("application/json")) {
                return LanguageModelResult.unavailable(request, INVALID_RESPONSE).withUsage(usage);
            }
            JsonObject message = StrictJson.object(StrictJson.parse(response.body()));
            usage = usage(message);
            if (!"message".equals(StrictJson.string(message.get("type")))
                    || !"assistant".equals(StrictJson.string(message.get("role")))) {
                return LanguageModelResult.unavailable(request, INVALID_RESPONSE).withUsage(usage);
            }
            if (request.prewarm()) {
                String stop = StrictJson.string(message.get("stop_reason"));
                return LanguageModelResult.unavailable(request, "refusal".equals(stop) ? "model_refused"
                        : LanguageModelResult.PREWARMED).withUsage(usage);
            }
            // Check before reading content: a refusal can carry an empty or partial content array.
            LanguageModelResult result = switch (StrictJson.string(message.get("stop_reason"))) {
                case "end_turn" -> {
                    ProposalOutput.Reply reply = ProposalOutput.validatedReply(request, replyText(message));
                    yield LanguageModelResult.completed(request, reply.text(), reply.action());
                }
                case "refusal" -> LanguageModelResult.unavailable(request, "model_refused");
                case "max_tokens" -> LanguageModelResult.unavailable(request, "model_output_truncated");
                default -> LanguageModelResult.unavailable(request, INVALID_RESPONSE);
            };
            return result.withUsage(usage);
        } catch (PersonaSheet.Rejected rejected) {
            // Its code names the part and the check only, never the reply's words, so it may be logged.
            return LanguageModelResult.unavailable(request, SHEET_REJECTED + rejected.code()).withUsage(usage);
        } catch (IOException | RuntimeException failure) {
            return LanguageModelResult.unavailable(request, INVALID_RESPONSE).withUsage(usage);
        }
    }

    /** The reply's billed token counts; a reply without readable counts has an unknown cost. */
    private static ModelUsage usage(JsonObject message) {
        try {
            JsonObject usage = StrictJson.object(message.get("usage"));
            return ModelUsage.measured(tokens(usage, "input_tokens", true), tokens(usage, "output_tokens", true),
                    tokens(usage, "cache_creation_input_tokens", false), tokens(usage, "cache_read_input_tokens", false));
        } catch (RuntimeException unreadable) {
            return ModelUsage.unknown();
        }
    }

    private static long tokens(JsonObject usage, String field, boolean required) {
        JsonElement value = usage.get(field);
        if (value == null || value.isJsonNull()) {
            if (required) {
                throw new IllegalArgumentException("Missing token count.");
            }
            return 0;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Token count is not a number.");
        }
        long count = value.getAsBigDecimal().longValueExact();
        if (count < 0) {
            throw new IllegalArgumentException("Negative token count.");
        }
        return count;
    }

    /** Returns the single text block; thinking and fallback markers are discarded, tools rejected. */
    private static String replyText(JsonObject message) {
        JsonElement content = message.get("content");
        if (content == null || !content.isJsonArray()) {
            throw new IllegalArgumentException("Expected content blocks.");
        }
        String text = null;
        for (JsonElement element : content.getAsJsonArray()) {
            JsonObject block = StrictJson.object(element);
            switch (StrictJson.string(block.get("type"))) {
                case "thinking", "redacted_thinking", "fallback" -> { }
                case "text" -> {
                    if (text != null) {
                        throw new IllegalArgumentException("Expected one text block.");
                    }
                    text = StrictJson.string(block.get("text"));
                }
                default -> throw new IllegalArgumentException("Unsupported content block.");
            }
        }
        if (text == null) {
            throw new IllegalArgumentException("No text block.");
        }
        return text;
    }

    private static String failureReason(ChatTransport.Response response) {
        return switch (response.statusCode()) {
            case 401, 403 -> "model_authentication_failed";
            case 402 -> "model_credit_exhausted";
            case 429, 529 -> "model_busy";
            case 400 -> creditMessage(response.body()) ? "model_credit_exhausted" : "model_http_error";
            default -> "model_http_error";
        };
    }

    /** The billing docs quote this text; a depleted balance is not always reported as a 402. */
    private static boolean creditMessage(String body) {
        try {
            JsonObject error = StrictJson.object(StrictJson.object(StrictJson.parse(body)).get("error"));
            return StrictJson.string(error.get("message")).toLowerCase(Locale.ROOT).contains("credit balance");
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }
}
