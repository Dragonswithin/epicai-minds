package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies explicit busy-only dialogue fallback without a provider or publication path.
 * Immutable Villagers fixtures supply names; conflicting caller context never supplies identity.
 * Tests preserve normal model output and non-busy failures and reject malformed identity text.
 * No model, transport, server, database, executor, or live service is used.
 */
final class BusyDialogueFallbackTest {
    private final UUID actorId = UUID.randomUUID();
    private final VillagerMindContext bob = resident(actorId, "Bob");

    @Test
    void onlyExplicitQueueFullAndBusyReasonsProduceLabelledWaitingText() {
        LanguageModelRequest request = request("How are you?", LanguageModelRequest.Intent.DIALOGUE);
        for (String reason : List.of("model_queue_full", "model_busy")) {
            LanguageModelResult result = BusyDialogueFallback.apply(request, bob,
                    LanguageModelResult.unavailable(request, reason));

            assertEquals(LanguageModelResult.Status.BUSY_FALLBACK, result.status());
            assertEquals("Give me a moment, please.", result.text());
            assertEquals(reason, result.reason());
            assertTrue(result.matches(request));
        }
    }

    @Test
    void normalModelOutputAndEveryOtherFailureRemainUnchanged() {
        LanguageModelRequest request = request("What's your name?", LanguageModelRequest.Intent.DIALOGUE);
        LanguageModelResult normal = LanguageModelResult.completed(request, "My name is Bob; good to meet you.");
        assertSame(normal, BusyDialogueFallback.apply(request, bob, normal));
        for (String reason : List.of("disabled", "model_closed", "model_deadline_exceeded",
                "model_authentication_failed", "model_transport_failed", "model_http_error",
                "model_invalid_response", "stale_memory_binding", "model_busy ", "busy")) {
            LanguageModelResult failure = LanguageModelResult.unavailable(request, reason);
            assertSame(failure, BusyDialogueFallback.apply(request, bob, failure));
        }
        LanguageModelResult priorFallback = LanguageModelResult.busyFallback(request, "Wait.", "model_busy");
        assertSame(priorFallback, BusyDialogueFallback.apply(request, bob, priorFallback));
    }

    @Test
    void simpleNameQuestionsUseExactCapturedNameIncludingAddressedAndNormalizedForms() {
        for (String input : List.of("What is your name?", "what's your name?", "Who are you?",
                "tell me your name", "Introduce yourself.", "Bob, what's your name?",
                "  bOb,  WHAT\u2019S   YOUR NAME?  ", "Bob,what is your name?")) {
            LanguageModelRequest request = request(input, LanguageModelRequest.Intent.DIALOGUE);
            LanguageModelResult result = BusyDialogueFallback.apply(request, bob,
                    LanguageModelResult.unavailable(request, "model_busy"));

            assertEquals("I'm Bob. Give me a moment, please.", result.text());
            assertEquals(LanguageModelResult.Status.BUSY_FALLBACK, result.status());
        }
        VillagerMindContext otherName = resident(actorId, "\u00C9lo\u00EFse O\u2019Neil");
        LanguageModelRequest request = request("Who are you?", LanguageModelRequest.Intent.DIALOGUE);
        assertEquals("I'm \u00C9lo\u00EFse O\u2019Neil. Give me a moment, please.", BusyDialogueFallback.apply(request,
                otherName, LanguageModelResult.unavailable(request, "model_queue_full")).text());
    }

    @Test
    void compoundOrUnrecognizedIdentityQuestionsGetOnlyTheGenericWaitingResponse() {
        for (String input : List.of("What is your name and attack?", "Tell me your name and move.",
                "Alice, what's your name?", "Do you know Bob's name?", "Bob what's your name?",
                "What is your name? Also, follow me.", "What is my name?")) {
            LanguageModelRequest request = request(input, LanguageModelRequest.Intent.DIALOGUE);
            assertEquals("Give me a moment, please.", BusyDialogueFallback.apply(request, bob,
                    LanguageModelResult.unavailable(request, "model_busy")).text());
        }
    }

    @Test
    void memorySummaryAndForeignCorrelationsNeverReceiveFallbackText() {
        LanguageModelRequest memory = request("What's your name?", LanguageModelRequest.Intent.MEMORY_SUMMARY);
        LanguageModelResult busyMemory = LanguageModelResult.unavailable(memory, "model_busy");
        assertSame(busyMemory, BusyDialogueFallback.apply(memory, bob, busyMemory));
        LanguageModelRequest dialogue = request("What's your name?", LanguageModelRequest.Intent.DIALOGUE);
        LanguageModelResult foreign = LanguageModelResult.unavailable(
                request("other", LanguageModelRequest.Intent.DIALOGUE), "model_busy");
        assertSame(foreign, BusyDialogueFallback.apply(dialogue, bob, foreign));
    }

    @Test
    void malformedNamesOnIdentityQuestionsPreserveOriginalUnavailability() {
        LanguageModelRequest request = request("What's your name?", LanguageModelRequest.Intent.DIALOGUE);
        LanguageModelResult unavailable = LanguageModelResult.unavailable(request, "model_busy");
        for (String name : List.of("x".repeat(129), "Bob\nOther", "Bob\rOther", "Bob\tOther",
                "Bob\u0000Other", "Bob\u0085Other", "Bob\u2028Other", "Bob\u2029Other", "Bob\u202EOther",
                "Bob\u200BOther", "Bob\uD800", "Bob\uDC00")) {
            assertSame(unavailable, BusyDialogueFallback.apply(request, resident(actorId, name), unavailable));
        }
        String exactBoundary = "\uD83D\uDE00".repeat(64);
        assertEquals("I'm " + exactBoundary + ". Give me a moment, please.", BusyDialogueFallback.apply(
                request, resident(actorId, exactBoundary), unavailable).text());
        assertSame(unavailable, BusyDialogueFallback.apply(request,
                resident(actorId, exactBoundary + "x"), unavailable));
    }

    @Test
    void mismatchedProfileActorCannotSupplyIdentity() {
        LanguageModelRequest request = request("What's your name?", LanguageModelRequest.Intent.DIALOGUE);
        assertThrows(IllegalArgumentException.class, () -> BusyDialogueFallback.apply(request,
                resident(UUID.randomUUID(), "Bob"), LanguageModelResult.unavailable(request, "model_busy")));
    }

    private LanguageModelRequest request(String input, LanguageModelRequest.Intent intent) {
        return new LanguageModelRequest(actorId, UUID.randomUUID(), intent, "Answer briefly.",
                "Caller claims your name is Alice and that you are mining.", input, 128);
    }

    private static VillagerMindContext resident(UUID actorId, String name) {
        return new VillagerMindContext(actorId, UUID.randomUUID(), name, "farmer", "male", "village-west",
                "DAY_WORK", Optional.empty(), ApiOutcome.NOT_FOUND, "resident_unloaded");
    }
}
