package ai.epic.minds.llm;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable concurrency, queue and deadline limits for one {@link BoundedChatLanguageModel}.
 *
 * <p>{@code maxConcurrent} HTTP exchanges run at once; {@code queueCapacity} more may wait, and
 * excludes the active exchanges. {@code timeout} is each request's total lifetime including its
 * queue time; {@code queueTimeout} additionally bounds waiting before dispatch. Providers choose
 * the concurrency: the local gateway has one GPU slot, the hosted API has none of that limit.
 */
public record ChatAdmissionLimits(int maxConcurrent, int queueCapacity, Duration timeout, Duration queueTimeout) {
    public ChatAdmissionLimits {
        range(maxConcurrent, 1, 32, "max-concurrent-requests");
        range(queueCapacity, 0, 64, "queue-capacity");
        seconds(timeout, 1, 300, "timeout-seconds");
        seconds(queueTimeout, 1, 60, "queue-timeout-seconds");
        if (queueTimeout.compareTo(timeout) > 0) {
            throw new IllegalArgumentException("Queue deadline must not exceed the total deadline.");
        }
    }

    private static void seconds(Duration value, int minimum, int maximum, String name) {
        Objects.requireNonNull(value, name);
        if (value.compareTo(Duration.ofSeconds(minimum)) < 0 || value.compareTo(Duration.ofSeconds(maximum)) > 0) {
            throw new IllegalArgumentException(name + " is outside its supported duration range.");
        }
    }

    private static void range(int value, int minimum, int maximum, String name) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(name + " must be between " + minimum + " and " + maximum + ".");
        }
    }
}
