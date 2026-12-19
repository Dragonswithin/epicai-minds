package ai.epic.minds.llm;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable limits and credential for the explicitly selected hosted Claude API provider.
 *
 * <p>Requests go only to Anthropic's fixed Messages endpoint over validated TLS, with
 * {@code x-api-key} authentication; the host is not configurable, so a typo cannot send the key
 * elsewhere. The caller supplies the Console API key; this record neither discovers secrets nor
 * starts a connection. Token ceilings are the wire {@code max_tokens} and include Claude's
 * thinking. {@code thinking} is {@link Thinking#ADAPTIVE} unless configuration turns it off, which
 * Claude Haiku 5.5 accepts and Opus 5.5 and Sonnet 5.5 reject with HTTP 400. {@code pricing} is what the spend
 * caps multiply token counts by, so it must be this model's real price, cache writes and reads
 * included. With {@code promptCaching} a dialogue request marks its stable prefix for Claude's
 * prompt cache ({@code ClaudeMessagesCodec}). Diagnostic text excludes the
 * model and credential.
 */
public record ClaudeSettings(
        String modelId, String apiKey, Effort effort, boolean refusalFallback, ChatAdmissionLimits admission,
        int dialogueTokens, int summaryTokens, Duration connectTimeout, int maxResponseBytes, ModelPricing pricing,
        Thinking thinking, boolean promptCaching
) implements ChatProviderSettings {
    public static final URI MESSAGES_ENDPOINT = URI.create("https://api.anthropic.com/v1/messages");
    /** Pinned wire version: a newer one is a reviewed change, not something a client drifts into. */
    static final String API_VERSION = "2026-10-21";
    /** Gates {@code fallbacks: "default"}; other server-side-fallback values reject that form. */
    static final String REFUSAL_FALLBACK_BETA = "server-side-fallback-2026-07-01";

    /**
     * Settings priced from {@link ModelPricing#known}.
     *
     * @throws IllegalArgumentException for a model whose price this build does not know
     */
    public ClaudeSettings(
            String modelId, String apiKey, Effort effort, boolean refusalFallback, ChatAdmissionLimits admission,
            int dialogueTokens, int summaryTokens, Duration connectTimeout, int maxResponseBytes) {
        this(modelId, apiKey, effort, refusalFallback, admission, dialogueTokens, summaryTokens, connectTimeout,
                maxResponseBytes, ModelPricing.known(modelId).orElseThrow(() -> new IllegalArgumentException(
                        "inference.claude.pricing must give the prices of a model this build does not know.")),
                Thinking.ADAPTIVE);
    }

    /** Settings whose dialogue requests mark nothing for the prompt cache. */
    public ClaudeSettings(
            String modelId, String apiKey, Effort effort, boolean refusalFallback, ChatAdmissionLimits admission,
            int dialogueTokens, int summaryTokens, Duration connectTimeout, int maxResponseBytes, ModelPricing pricing,
            Thinking thinking) {
        this(modelId, apiKey, effort, refusalFallback, admission, dialogueTokens, summaryTokens, connectTimeout,
                maxResponseBytes, pricing, thinking, false);
    }

    /**
     * These settings for another model at its own prices and with its own dialogue output ceiling, and
     * the same key, effort, limits and timeouts.
     */
    public ClaudeSettings withModel(String model, ModelPricing prices, int dialogueOutputTokens) {
        return new ClaudeSettings(model, apiKey, effort, refusalFallback, admission, dialogueOutputTokens, summaryTokens,
                connectTimeout, maxResponseBytes, prices, thinking, promptCaching);
    }

    /** These settings with {@code inference.claude.prompt-caching} as given. */
    public ClaudeSettings withPromptCaching(boolean caching) {
        return new ClaudeSettings(modelId, apiKey, effort, refusalFallback, admission, dialogueTokens, summaryTokens,
                connectTimeout, maxResponseBytes, pricing, thinking, caching);
    }

    public ClaudeSettings {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(apiKey, "apiKey");
        Objects.requireNonNull(effort, "effort");
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(pricing, "pricing");
        Objects.requireNonNull(thinking, "thinking");
        if (thinking == Thinking.DISABLED && (effort == Effort.XHIGH || effort == Effort.MAX)) {
            throw new IllegalArgumentException("inference.claude.thinking disabled needs effort low, medium or high.");
        }
        if (modelId.isBlank() || modelId.length() > 128 || !modelId.matches("[A-Za-z0-9._:@-]+")) {
            throw new IllegalArgumentException("Configure one explicit Claude model identifier.");
        }
        if (apiKey.isEmpty() || apiKey.length() > 4096 || !apiKey.matches("[A-Za-z0-9._~+/=-]+")) {
            throw new IllegalArgumentException("Configure a Claude API key.");
        }
        if (dialogueTokens < 1 || dialogueTokens > LanguageModelRequest.MAX_OUTPUT_TOKENS) {
            throw new IllegalArgumentException("dialogue-max-tokens is outside its supported range.");
        }
        if (summaryTokens < 1 || summaryTokens > LanguageModelRequest.MAX_OUTPUT_TOKENS) {
            throw new IllegalArgumentException("summary-max-tokens is outside its supported range.");
        }
        ChatEndpoint.requireLimits(connectTimeout, maxResponseBytes);
        if (connectTimeout.compareTo(admission.timeout()) > 0) {
            throw new IllegalArgumentException("Connect deadline must not exceed the total deadline.");
        }
    }

    @Override
    public String label() {
        return "claude";
    }

    @Override
    public ChatEndpoint chatEndpoint() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-api-key", apiKey);
        headers.put("anthropic-version", API_VERSION);
        if (refusalFallback) {
            headers.put("anthropic-beta", REFUSAL_FALLBACK_BETA);
        }
        return new ChatEndpoint(MESSAGES_ENDPOINT, headers, connectTimeout, maxResponseBytes);
    }

    @Override
    public ChatProtocol protocol() {
        return new ClaudeMessagesCodec(this);
    }

    @Override
    public int maxOutputTokens(LanguageModelRequest.Intent intent) {
        // A character sheet, a conversation's memories and two residents' exchange are several lines, so they
        // get the larger ceiling, as speech does.
        return intent == LanguageModelRequest.Intent.MEMORY_SUMMARY ? summaryTokens : dialogueTokens;
    }

    @Override
    public String toString() {
        return "ClaudeSettings[configured hosted provider]";
    }

    /** Whether the model may think before it replies. */
    public enum Thinking {
        /** The model decides; {@code thinking} is left out of the request. */
        ADAPTIVE,
        /** {@code thinking: {type: disabled}}: fastest and cheapest, accepted only by some models. */
        DISABLED
    }

    /** The Messages API's {@code output_config.effort} levels; this bounds thinking depth and spend. */
    public enum Effort {
        LOW, MEDIUM, HIGH, XHIGH, MAX;

        String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
