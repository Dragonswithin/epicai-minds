package ai.epic.minds.llm;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable limits and credentials for one explicitly configured local admission provider.
 *
 * <p>The endpoint is a literal loopback HTTP chat-completions URL, never a hostname,
 * redirect, hosted fallback or model-management route. The caller supplies the public
 * admission credential; this record neither discovers secrets nor starts a connection.
 * {@link #admission()} allows as many exchanges at once as {@code inference.local.max-concurrent-requests}
 * says (default 1), which must not exceed the server's own slots ({@code llama-server -np}): each slot
 * answers one request and keeps its own prompt cache, and an exchange beyond them waits inside the
 * server, past this provider's queue bound.
 * Token ceilings cover all generated tokens, not guaranteed visible output lengths.
 * Diagnostic text deliberately excludes the endpoint, model and credential.
 */
public record LocalChatSettings(
        URI endpoint, String modelId, String apiKey, ChatAdmissionLimits admission,
        int dialogueTokens, int summaryTokens, Duration connectTimeout, int maxResponseBytes
) implements ChatProviderSettings {
    public LocalChatSettings {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(apiKey, "apiKey");
        Objects.requireNonNull(admission, "admission");
        if (!"http".equals(endpoint.getScheme())
                || !("127.0.0.1".equals(endpoint.getHost()) || "[::1]".equals(endpoint.getHost()))
                || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || !"/v1/chat/completions".equals(endpoint.getRawPath())
                || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("Local chat requires a literal loopback HTTP admission endpoint.");
        }
        if (modelId.isBlank() || modelId.length() > 128 || modelId.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Configure one explicit model identifier of at most 128 characters.");
        }
        if (apiKey.isEmpty() || apiKey.length() > 4096 || !apiKey.matches("[A-Za-z0-9._~+/=-]+")) {
            throw new IllegalArgumentException("Configure the public admission bearer credential.");
        }
        range(dialogueTokens, 1, LanguageModelRequest.MAX_OUTPUT_TOKENS, "dialogue-max-tokens");
        range(summaryTokens, 1, LanguageModelRequest.MAX_OUTPUT_TOKENS, "summary-max-tokens");
        ChatEndpoint.requireLimits(connectTimeout, maxResponseBytes);
        if (connectTimeout.compareTo(admission.timeout()) > 0) {
            throw new IllegalArgumentException("Connect deadline must not exceed the total deadline.");
        }
    }

    private static void range(int value, int minimum, int maximum, String name) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(name + " must be between " + minimum + " and " + maximum + ".");
        }
    }

    @Override
    public String label() {
        return "local-chat";
    }

    @Override
    public ChatEndpoint chatEndpoint() {
        return new ChatEndpoint(endpoint, Map.of("Authorization", "Bearer " + apiKey),
                connectTimeout, maxResponseBytes);
    }

    @Override
    public ChatProtocol protocol() {
        return new LocalChatCodec(modelId, dialogueTokens, summaryTokens);
    }

    /** A local model bills nothing, so only request-rate limits apply to it. */
    @Override
    public ModelPricing pricing() {
        return ModelPricing.FREE;
    }

    @Override
    public int maxOutputTokens(LanguageModelRequest.Intent intent) {
        // A character sheet, a conversation's memories and two residents' exchange are several lines, so they
        // get the larger ceiling, as speech does.
        return intent == LanguageModelRequest.Intent.MEMORY_SUMMARY ? summaryTokens : dialogueTokens;
    }

    @Override
    public String toString() {
        return "LocalChatSettings[configured local admission provider]";
    }
}
