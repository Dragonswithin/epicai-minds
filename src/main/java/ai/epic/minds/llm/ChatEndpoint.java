package ai.epic.minds.llm;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Where and how {@link JdkChatTransport} reaches one provider.
 *
 * <p>The owning settings record has already validated the URI's policy. {@code headers} carry the
 * provider's credential and protocol headers, so {@link #toString()} names neither. This value
 * opens no connection. {@code maxResponseBytes} bounds the complete response on the wire.
 */
public record ChatEndpoint(URI uri, Map<String, String> headers, Duration connectTimeout, int maxResponseBytes) {
    public ChatEndpoint {
        Objects.requireNonNull(uri, "uri");
        headers = Map.copyOf(headers);
        requireLimits(connectTimeout, maxResponseBytes);
    }

    /** Lets settings reject bad transport limits while parsing, before an endpoint is built. */
    static void requireLimits(Duration connectTimeout, int maxResponseBytes) {
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        if (connectTimeout.compareTo(Duration.ofSeconds(1)) < 0 || connectTimeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("connect-timeout-seconds is outside its supported duration range.");
        }
        if (maxResponseBytes < 1024 || maxResponseBytes > 1_048_576) {
            throw new IllegalArgumentException("max-response-bytes must be between 1024 and 1048576.");
        }
    }

    @Override
    public String toString() {
        return "ChatEndpoint[configured provider]";
    }
}
