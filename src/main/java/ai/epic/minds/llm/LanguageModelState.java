package ai.epic.minds.llm;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * What one provider's admission is doing at this moment and how its latest requests ended, as
 * {@link LanguageModel#states} reports it to an operator or an AI tool.
 *
 * <p>It is a record of what this process saw: nothing is asked of the provider, so a provider that
 * failed or recovered since the last request reads as it was then. It holds stable reason codes
 * and ages, never an address, a key, a prompt or a reply.
 *
 * @param running requests a provider has now
 * @param maxConcurrent the most it may have at once ({@code inference.<provider>.max-concurrent-requests})
 * @param waiting requests waiting for one of those places
 * @param queueCapacity the most that may wait; a further request ends {@code model_queue_full} at once
 * @param closed whether admission has stopped for good
 * @param lastFailure the latest request that ended without a usable reply; empty when none has
 * @param sinceLastAnswer the time since the latest usable reply; empty when there was none
 */
public record LanguageModelState(int running, int maxConcurrent, int waiting, int queueCapacity, boolean closed,
                                 Optional<Failure> lastFailure, Optional<Duration> sinceLastAnswer) {
    public LanguageModelState {
        Objects.requireNonNull(lastFailure, "lastFailure");
        Objects.requireNonNull(sinceLastAnswer, "sinceLastAnswer");
    }

    /**
     * How the latest failed request ended.
     *
     * @param code its stable reason code, such as {@code model_transport_failed}
     * @param since the time since it ended
     */
    public record Failure(String code, Duration since) {
        public Failure {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(since, "since");
        }
    }

    /** Whether a further request would be turned away because every place, waiting ones included, is taken. */
    public boolean full() {
        return running >= maxConcurrent && waiting >= queueCapacity;
    }

    /** Whether the latest request that ended is the failed one, with no usable reply since. */
    public boolean failing() {
        return lastFailure.filter(failure -> sinceLastAnswer.filter(answer -> answer.compareTo(failure.since()) < 0)
                .isEmpty()).isPresent();
    }
}
