package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies what {@link BoundedChatLanguageModel} reports as each result's {@link ModelUsage}: the
 * protocol's measured counts for a reply that was read, an unknown cost for a request that was sent
 * and not answered, and nothing for a request that was never sent. A manual scheduler and clock
 * and a fake transport and protocol stand in for time, HTTP and a provider.
 */
final class BoundedChatUsageTest {
    private static final ModelUsage MEASURED = ModelUsage.measured(1_200, 40, 0, 0);
    private final ManualChatScheduler scheduler = new ManualChatScheduler();
    private final List<CompletableFuture<ChatTransport.Response>> sent = new ArrayList<>();
    private final ChatTransport transport = (body, timeout) -> {
        CompletableFuture<ChatTransport.Response> response = new CompletableFuture<>();
        sent.add(response);
        return new ChatTransport.Exchange() {
            @Override
            public CompletableFuture<ChatTransport.Response> completion() {
                return response;
            }

            @Override
            public void cancel() {
            }
        };
    };
    /** Replies with measured usage on 200 and with nothing billable on any other status. */
    private final ChatProtocol protocol = new ChatProtocol() {
        @Override
        public String encode(LanguageModelRequest request) {
            return "{}";
        }

        @Override
        public LanguageModelResult decode(LanguageModelRequest request, ChatTransport.Response response) {
            return response.statusCode() == 200 ? LanguageModelResult.completed(request, "answer").withUsage(MEASURED)
                    : LanguageModelResult.unavailable(request, "model_busy");
        }
    };
    private final BoundedChatLanguageModel model = new BoundedChatLanguageModel(transport, protocol,
            new ChatAdmissionLimits(1, 0, Duration.ofSeconds(20), Duration.ofSeconds(5)), reason -> { },
            scheduler, scheduler);

    @AfterEach
    void closeProvider() {
        model.close();
    }

    @Test
    void anAnsweredRequestKeepsItsMeasuredCountsAndGainsTheElapsedTime() {
        CompletableFuture<LanguageModelResult> result = model.generate(request());
        scheduler.runImmediate();
        scheduler.advance(Duration.ofMillis(750));
        sent.getFirst().complete(new ChatTransport.Response(200, "application/json", "{}"));

        assertEquals(MEASURED.withElapsedMillis(750), result.join().usage());
    }

    @Test
    void aReplyReadAfterTheDeadlineIsUnusableAndStillCarriesWhatItCost() {
        CompletableFuture<LanguageModelResult> result = model.generate(request());
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(20));
        sent.getFirst().complete(new ChatTransport.Response(200, "application/json", "{}"));

        assertEquals("model_deadline_exceeded", result.join().reason());
        assertEquals(ModelUsage.Billing.MEASURED, result.join().usage().billing());
        assertEquals(1_200, result.join().usage().inputTokens());
    }

    @Test
    void aSentRequestWithoutAReplyHasAnUnknownCost() {
        CompletableFuture<LanguageModelResult> failed = model.generate(request());
        scheduler.runImmediate();
        sent.getFirst().completeExceptionally(new IllegalStateException("connection reset"));
        assertEquals("model_transport_failed", failed.join().reason());
        assertEquals(ModelUsage.Billing.UNKNOWN, failed.join().usage().billing());

        CompletableFuture<LanguageModelResult> timedOut = model.generate(request());
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(20));
        scheduler.runDueTimers();
        assertEquals("model_deadline_exceeded", timedOut.join().reason());
        assertEquals(ModelUsage.Billing.UNKNOWN, timedOut.join().usage().billing());
    }

    @Test
    void aRequestThatWasNeverSentOrThatTheProviderRejectedCostsNothing() {
        CompletableFuture<LanguageModelResult> active = model.generate(request());
        CompletableFuture<LanguageModelResult> overflow = model.generate(request());
        assertEquals("model_queue_full", overflow.join().reason());
        assertEquals(ModelUsage.NONE, overflow.join().usage());

        scheduler.runImmediate();
        sent.getFirst().complete(new ChatTransport.Response(429, "application/json", "{}"));
        assertEquals("model_busy", active.join().reason());
        assertEquals(ModelUsage.Billing.NONE, active.join().usage().billing());
        assertTrue(active.join().usage().elapsedMillis() >= 0);
    }

    private static LanguageModelRequest request() {
        return new LanguageModelRequest(UUID.randomUUID(), UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "", "", "Hello", 128);
    }
}
