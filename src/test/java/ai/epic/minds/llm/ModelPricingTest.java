package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pins the built-in Claude prices and the arithmetic the spend caps depend on, with no provider
 * contact. The prices are the ones Anthropic published on 2026-11-09; a change there needs a
 * reviewed change here.
 */
final class ModelPricingTest {
    @Test
    void knownClaudeModelsCarryTheirPublishedPricesInNanoUsdPerToken() {
        assertEquals(new ModelPricing(100, 500, 125, 10), ModelPricing.known("claude-haiku-5-5").orElseThrow());
        assertEquals(new ModelPricing(2_000, 10_000, 2_500, 100), ModelPricing.known("claude-sonnet-5-5").orElseThrow());
        assertEquals(new ModelPricing(4_000, 20_000, 5_000, 200), ModelPricing.known("claude-opus-5-5").orElseThrow());
        assertTrue(ModelPricing.known("claude-haiku-4-5").isEmpty(), "An unlisted model is never priced by guess.");
        assertTrue(ModelPricing.known(null).isEmpty());
    }

    @Test
    void measuredUsageIsPricedExactlyAndUnmeasuredUsageCostsNothingHere() {
        ModelPricing haiku = ModelPricing.known("claude-haiku-5-5").orElseThrow();
        // 2,000 input, 150 output, 1,000 cache write, 4,000 cache read tokens.
        assertEquals(2_000 * 100 + 150 * 500 + 1_000 * 125 + 4_000 * 10,
                haiku.costNanoUsd(ModelUsage.measured(2_000, 150, 1_000, 4_000)));
        assertEquals(0, haiku.costNanoUsd(ModelUsage.unknown()));
        assertEquals(0, haiku.costNanoUsd(ModelUsage.NONE));
        assertEquals(0, ModelPricing.FREE.costNanoUsd(ModelUsage.measured(1_000_000, 1_000_000, 0, 0)));
    }

    @Test
    void worstCasePricesEveryInputTokenAtTheDearerInputRate() {
        ModelPricing haiku = ModelPricing.known("claude-haiku-5-5").orElseThrow();
        assertEquals(3_000 * 125 + 2_048 * 500, haiku.worstCaseNanoUsd(3_000, 2_048));
    }

    @Test
    void configuredPricesConvertFromUsdPerMillionTokensAndRejectNonsense() {
        assertEquals(new ModelPricing(100, 500, 125, 10), ModelPricing.ofUsdPerMillionTokens(0.10, 0.50, 0.125, 0.01));
        assertThrows(IllegalArgumentException.class, () -> ModelPricing.ofUsdPerMillionTokens(-1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> ModelPricing.ofUsdPerMillionTokens(1, 1_000.5, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> ModelPricing.ofUsdPerMillionTokens(Double.NaN, 1, 1, 1));
    }
}
