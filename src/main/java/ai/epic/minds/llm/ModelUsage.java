package ai.epic.minds.llm;

import java.util.Objects;

/**
 * What one provider request used, or why that is not known, carried on every {@link LanguageModelResult}.
 *
 * <p>A {@link ChatProtocol} reports {@link Billing#MEASURED} token counts when the provider's reply
 * stated them. {@link BoundedChatLanguageModel} reports {@link Billing#UNKNOWN} for a request that
 * left this process without a reply it could read (a timeout, a transport failure, an unreadable
 * body), and leaves {@link Billing#NONE} on a request that was never sent or that the provider
 * rejected before running a model. The spend owner charges {@code UNKNOWN} at its reserved worst
 * case, because a provider can bill work whose reply never arrived.
 *
 * <p>Token counts are the provider's own. Cache writes and cache reads are counted apart from
 * {@code inputTokens}, as the Claude API reports them. {@code elapsedMillis} is the wall time from
 * admission to the result, queue wait included; it is zero until the admission owner sets it.
 *
 * @param billing whether token counts are present, absent because nothing ran, or unknown
 * @param inputTokens uncached input tokens
 * @param outputTokens generated tokens, including any reasoning the provider bills
 * @param cacheWriteTokens input tokens written to a prompt cache
 * @param cacheReadTokens input tokens read from a prompt cache
 * @param elapsedMillis milliseconds from admission to result, at least 0
 */
public record ModelUsage(Billing billing, long inputTokens, long outputTokens,
                         long cacheWriteTokens, long cacheReadTokens, long elapsedMillis) {
    /** Nothing billable happened: the request was not sent, or the provider refused to run it. */
    public static final ModelUsage NONE = new ModelUsage(Billing.NONE, 0, 0, 0, 0, 0);

    public ModelUsage {
        Objects.requireNonNull(billing, "billing");
        if (inputTokens < 0 || outputTokens < 0 || cacheWriteTokens < 0 || cacheReadTokens < 0 || elapsedMillis < 0) {
            throw new IllegalArgumentException("Model usage counts must not be negative.");
        }
        if (billing != Billing.MEASURED && (inputTokens | outputTokens | cacheWriteTokens | cacheReadTokens) != 0) {
            throw new IllegalArgumentException("Only measured usage carries token counts.");
        }
    }

    /** Token counts the provider reported for a request it ran. */
    public static ModelUsage measured(long inputTokens, long outputTokens, long cacheWriteTokens, long cacheReadTokens) {
        return new ModelUsage(Billing.MEASURED, inputTokens, outputTokens, cacheWriteTokens, cacheReadTokens, 0);
    }

    /** A request that was sent and whose cost could not be read. */
    public static ModelUsage unknown() {
        return new ModelUsage(Billing.UNKNOWN, 0, 0, 0, 0, 0);
    }

    /** The same usage with the admission owner's elapsed time. */
    public ModelUsage withElapsedMillis(long milliseconds) {
        return new ModelUsage(billing, inputTokens, outputTokens, cacheWriteTokens, cacheReadTokens,
                Math.max(0, milliseconds));
    }

    /** How a result's cost is known. */
    public enum Billing {
        /** No provider work to pay for. */
        NONE,
        /** The provider reported token counts. */
        MEASURED,
        /** Sent, with no readable usage: charge the reserved worst case. */
        UNKNOWN
    }
}
