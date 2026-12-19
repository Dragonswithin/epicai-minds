package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies the pure Java generation boundary without HTTP, model startup, or Paper.
 * Covers actor/request/intent correlation, prompt/output bounds, and disabled
 * inference's explicit unavailable outcome and busy fallback labelling so callers cannot
 * mistake a canned waiting response for successful model generation.
 */
final class LanguageModelBoundaryTest {
    private static final UUID ACTOR = UUID.fromString("a643f8ec-79cf-4287-b273-606381cbf193");
    private static final UUID REQUEST = UUID.fromString("de4fa602-4e38-4a0c-8331-6ca1f021fdaa");

    @Test
    void disabledModelImmediatelyReturnsCorrelatedUnavailabilityForBothIntents() {
        LanguageModel model = new DisabledLanguageModel();
        for (LanguageModelRequest.Intent intent : LanguageModelRequest.Intent.values()) {
            LanguageModelRequest request = request(intent, "Hello", 96);
            var future = model.generate(request);

            assertTrue(future.isDone());
            LanguageModelResult result = future.join();
            assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
            assertTrue(result.matches(request));
            assertEquals("", result.text());
            assertFalse(result.reason().isBlank());
        }
    }

    @Test
    void completionRejectsForeignActorRequestAndIntent() {
        LanguageModelRequest request = request(LanguageModelRequest.Intent.DIALOGUE, "Hello", 96);
        LanguageModelResult result = LanguageModelResult.completed(request, "Good morning.");

        assertTrue(result.matches(request));
        assertFalse(result.matches(new LanguageModelRequest(UUID.randomUUID(), REQUEST,
                request.intent(), "", "", "Hello", 96)));
        assertFalse(result.matches(new LanguageModelRequest(ACTOR, UUID.randomUUID(),
                request.intent(), "", "", "Hello", 96)));
        assertFalse(result.matches(request(LanguageModelRequest.Intent.MEMORY_SUMMARY, "Hello", 96)));
        assertFalse(result.matches(null));
    }

    @Test
    void promptHasInputAndAggregateCharacterBoundsWithoutSilentTruncation() {
        String maxInput = "x".repeat(LanguageModelRequest.MAX_INPUT_CHARACTERS);
        assertEquals(maxInput, request(LanguageModelRequest.Intent.DIALOGUE, maxInput, 1).input());
        assertThrows(IllegalArgumentException.class,
                () -> request(LanguageModelRequest.Intent.DIALOGUE, maxInput + "x", 1));
        assertThrows(IllegalArgumentException.class,
                () -> request(LanguageModelRequest.Intent.DIALOGUE, " \n", 1));

        String context = "x".repeat(LanguageModelRequest.MAX_PROMPT_CHARACTERS - 2);
        new LanguageModelRequest(ACTOR, REQUEST, LanguageModelRequest.Intent.MEMORY_SUMMARY,
                "i", context, "x", 1);
        assertThrows(IllegalArgumentException.class, () -> new LanguageModelRequest(
                ACTOR, REQUEST, LanguageModelRequest.Intent.MEMORY_SUMMARY, "ii", context, "x", 1));
    }

    @Test
    void outputTokenCeilingMustBePositiveAndBounded() {
        assertThrows(IllegalArgumentException.class,
                () -> request(LanguageModelRequest.Intent.DIALOGUE, "Hello", 0));
        assertThrows(IllegalArgumentException.class, () -> request(
                LanguageModelRequest.Intent.DIALOGUE, "Hello", LanguageModelRequest.MAX_OUTPUT_TOKENS + 1));
        request(LanguageModelRequest.Intent.DIALOGUE, "Hello", LanguageModelRequest.MAX_OUTPUT_TOKENS);
    }

    @Test
    void unavailableCannotContainGeneratedTextAndCompletedCannotBeEmpty() {
        LanguageModelRequest request = request(LanguageModelRequest.Intent.DIALOGUE, "Hello", 96);
        assertThrows(IllegalArgumentException.class, () -> new LanguageModelResult(
                ACTOR, REQUEST, request.intent(), LanguageModelResult.Status.UNAVAILABLE, "Hello", "Disabled"));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.completed(request, ""));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.unavailable(request, ""));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.completed(
                request, "x".repeat(LanguageModelResult.MAX_TEXT_CHARACTERS + 1)));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.unavailable(
                request, "x".repeat(LanguageModelResult.MAX_REASON_CHARACTERS + 1)));
    }

    @Test
    void busyFallbackIsCorrelatedAndRequiresBothTextAndReason() {
        LanguageModelRequest request = request(LanguageModelRequest.Intent.DIALOGUE, "Hello", 96);
        LanguageModelResult fallback = LanguageModelResult.busyFallback(
                request, "Give me a moment, please.", "model_busy");

        assertEquals(LanguageModelResult.Status.BUSY_FALLBACK, fallback.status());
        assertTrue(fallback.matches(request));
        assertEquals("model_busy", fallback.reason());
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(request, "", "busy"));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(request, "Wait.", " "));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(
                request, "Wait.", "model_deadline_exceeded"));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(
                request(LanguageModelRequest.Intent.MEMORY_SUMMARY, "Summarize", 96), "Wait.", "model_busy"));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(
                request, "x".repeat(LanguageModelResult.MAX_TEXT_CHARACTERS + 1), "busy"));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelResult.busyFallback(
                request, "Wait.", "x".repeat(LanguageModelResult.MAX_REASON_CHARACTERS + 1)));
    }

    private static LanguageModelRequest request(
            LanguageModelRequest.Intent intent, String input, int maxOutputTokens) {
        return new LanguageModelRequest(ACTOR, REQUEST, intent, "", "", input, maxOutputTokens);
    }
}
