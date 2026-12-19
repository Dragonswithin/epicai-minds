package ai.epic.minds.llm;

import java.util.Optional;

/**
 * Token prices for one provider model, in billionths of a US dollar (nano-USD) per token.
 *
 * <p>Whole nano-USD per token keeps every published price exact: 0.10 USD per million tokens is
 * 100 nano-USD per token. The spend owner multiplies these by {@link ModelUsage} counts; nothing
 * here contacts a provider. {@link #known} holds the Claude prices checked against Anthropic's
 * pricing page on 2026-11-09. A request's character budget is not a tokenizer/context bound.
 * A model outside that table needs its prices in
 * configuration ({@code inference.claude.pricing}); a wrong price makes every spend cap wrong by
 * the same factor, so prices are never guessed.
 *
 * @param inputNanoUsdPerToken price of an uncached input token
 * @param outputNanoUsdPerToken price of a generated token
 * @param cacheWriteNanoUsdPerToken price of an input token written to a prompt cache
 * @param cacheReadNanoUsdPerToken price of an input token read from a prompt cache
 */
public record ModelPricing(long inputNanoUsdPerToken, long outputNanoUsdPerToken,
                           long cacheWriteNanoUsdPerToken, long cacheReadNanoUsdPerToken) {
    /** A provider that bills nothing, such as a local model. */
    public static final ModelPricing FREE = new ModelPricing(0, 0, 0, 0);
    /** Highest price a configuration may state: 1,000 USD per million tokens. */
    private static final long MAX_NANO_USD_PER_TOKEN = 1_000_000;

    public ModelPricing {
        for (long price : new long[] {inputNanoUsdPerToken, outputNanoUsdPerToken,
                cacheWriteNanoUsdPerToken, cacheReadNanoUsdPerToken}) {
            if (price < 0 || price > MAX_NANO_USD_PER_TOKEN) {
                throw new IllegalArgumentException("Token prices must be 0..1000 USD per million tokens.");
            }
        }
    }

    /** The built-in price of a current Claude model, or empty for a model this build does not know. */
    public static Optional<ModelPricing> known(String modelId) {
        return Optional.ofNullable(switch (modelId == null ? "" : modelId) {
            case "claude-haiku-5-5" -> ofUsdPerMillionTokens(0.10, 0.50, 0.125, 0.01);
            case "claude-sonnet-5-5" -> ofUsdPerMillionTokens(2.00, 10.00, 2.50, 0.10);
            case "claude-opus-5-5" -> ofUsdPerMillionTokens(4.00, 20.00, 5.00, 0.20);
            default -> null;
        });
    }

    /**
     * Prices as providers publish them, in US dollars per million tokens.
     *
     * @throws IllegalArgumentException for a price that is not finite or outside 0..1000
     */
    public static ModelPricing ofUsdPerMillionTokens(double input, double output, double cacheWrite, double cacheRead) {
        return new ModelPricing(nano(input), nano(output), nano(cacheWrite), nano(cacheRead));
    }

    /** The cost of measured usage; unmeasured usage costs nothing here and is charged by its reservation. */
    public long costNanoUsd(ModelUsage usage) {
        if (usage.billing() != ModelUsage.Billing.MEASURED) {
            return 0;
        }
        return Math.addExact(
                Math.addExact(Math.multiplyExact(usage.inputTokens(), inputNanoUsdPerToken),
                        Math.multiplyExact(usage.outputTokens(), outputNanoUsdPerToken)),
                Math.addExact(Math.multiplyExact(usage.cacheWriteTokens(), cacheWriteNanoUsdPerToken),
                        Math.multiplyExact(usage.cacheReadTokens(), cacheReadNanoUsdPerToken)));
    }

    /** Every input token at the highest configured input, cache-write or cache-read price. */
    public long worstCaseNanoUsd(long inputTokens, long outputTokens) {
        return Math.addExact(
                Math.multiplyExact(inputTokens, Math.max(inputNanoUsdPerToken,
                        Math.max(cacheWriteNanoUsdPerToken, cacheReadNanoUsdPerToken))),
                Math.multiplyExact(outputTokens, outputNanoUsdPerToken));
    }

    private static long nano(double usdPerMillionTokens) {
        if (!Double.isFinite(usdPerMillionTokens) || usdPerMillionTokens < 0 || usdPerMillionTokens > 1000) {
            throw new IllegalArgumentException("Token prices must be 0..1000 USD per million tokens.");
        }
        return Math.round(usdPerMillionTokens * 1000.0);
    }
}
