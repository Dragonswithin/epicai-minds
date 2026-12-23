package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.runtime.villagers.BusyDialogueFallback;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies bounded admission, priority, deadlines, cancellation, and response handling offline,
 * through the local protocol except where a test supplies its own limits.
 * A manual scheduler/clock and owned fake exchanges expose exact dispatch and cleanup boundaries;
 * tests use no real executor, sleeps, sockets, model, database, or server. Late fake completions
 * remain deliverable after cancellation to prove that stale output cannot reach callers.
 * HTTP status regressions also check the consumer fallback boundary: generic 503 faults
 * remain unavailable, while explicit 429 overload may produce labelled waiting speech.
 */
final class BoundedChatLanguageModelTest {
    private static final String MODEL = "test-model";
    private ManualChatScheduler scheduler;
    private FakeTransport transport;
    private BoundedChatLanguageModel model;
    private final List<String> reported = new ArrayList<>();

    @BeforeEach
    void createProvider() {
        start(8, 20, 5);
    }

    @AfterEach
    void closeProvider() {
        model.close();
        assertTrue(scheduler.isShutdown());
        assertEquals(0, scheduler.pendingTasks());
    }

    @Test
    void boundsTheSharedQueueAndDispatchesOnlyOneActiveExchange() {
        start(2, 20, 5);
        CompletableFuture<LanguageModelResult> first = dialogue("first");
        CompletableFuture<LanguageModelResult> second = summary("second");
        CompletableFuture<LanguageModelResult> third = dialogue("third");
        CompletableFuture<LanguageModelResult> overflow = summary("overflow");
        assertUnavailable(overflow, "model_queue_full");
        assertTrue(transport.sent.isEmpty());

        scheduler.runImmediate();
        assertEquals(List.of("first"), transport.names());
        assertFalse(first.isDone());
        assertFalse(second.isDone());
        assertFalse(third.isDone());
        transport.at(0).succeed();
        assertEquals(List.of("first"), transport.names());
        scheduler.runImmediate();
        assertEquals(List.of("first", "third"), transport.names());
        assertEquals(0, transport.at(0).cancellations);
    }

    @Test
    void runsUpToTheConcurrencyLimitAndKeepsThePriorityQueueBehindIt() {
        start(2, 2, 20, 5);
        CompletableFuture<LanguageModelResult> first = dialogue("first");
        CompletableFuture<LanguageModelResult> second = dialogue("second");
        summary("third");
        dialogue("fourth");
        assertUnavailable(dialogue("overflow"), "model_queue_full");
        scheduler.runImmediate();
        assertEquals(List.of("first", "second"), transport.names());

        transport.at(1).succeed();
        assertCompleted(second, "answer");
        scheduler.runImmediate();
        assertEquals(List.of("first", "second", "fourth"), transport.names());
        assertFalse(first.isDone());

        transport.at(0).succeed();
        assertCompleted(first, "answer");
        scheduler.runImmediate();
        assertEquals(List.of("first", "second", "fourth", "third"), transport.names());
    }

    @Test
    void reportsEachChangeOfFailureOnceAndRearmsAfterSuccess() {
        for (int status : new int[] {401, 401, 500}) {
            dialogue("failing");
            scheduler.runImmediate();
            transport.last().response.complete(new ChatTransport.Response(status, "application/json", "{}"));
        }
        assertEquals(List.of("model_authentication_failed", "model_http_error"), reported);

        dialogue("working");
        scheduler.runImmediate();
        transport.last().succeed();
        dialogue("failing again");
        scheduler.runImmediate();
        transport.last().response.complete(new ChatTransport.Response(500, "application/json", "{}"));
        assertEquals(List.of("model_authentication_failed", "model_http_error", "model_http_error"), reported);
    }

    @Test
    void itsStateShowsThePlacesTakenAndHowTheLatestRequestsEndedWithoutSendingOne() {
        start(1, 1, 20, 5);
        assertEquals(new LanguageModelState(0, 1, 0, 1, false, Optional.empty(), Optional.empty()), state());
        dialogue("first");
        scheduler.runImmediate();
        summary("second");
        assertUnavailable(dialogue("overflow"), "model_queue_full");
        assertTrue(state().full());
        assertEquals(1, state().waiting());
        assertFalse(state().failing(), "a request turned away here says nothing of the provider");

        transport.at(0).response.complete(new ChatTransport.Response(500, "application/json", "{}"));
        scheduler.advance(Duration.ofSeconds(3));
        assertEquals(Optional.of(new LanguageModelState.Failure("model_http_error", Duration.ofSeconds(3))),
                state().lastFailure());
        assertTrue(state().failing() && state().sinceLastAnswer().isEmpty());

        scheduler.runImmediate();
        transport.at(1).succeed();
        scheduler.advance(Duration.ofSeconds(1));
        assertFalse(state().failing(), "a usable reply came after the failure");
        assertEquals(Optional.of(Duration.ofSeconds(1)), state().sinceLastAnswer());
        assertEquals(List.of("first", "second"), transport.names());
        model.close();
        assertTrue(state().closed());
    }

    private LanguageModelState state() {
        List<LanguageModelState> states = model.states();
        assertEquals(1, states.size());
        return states.getFirst();
    }

    @Test
    void aCachePrewarmThatReachedTheModelIsNotReportedAsAFailureAndRearmsTheReporter() {
        dialogue("failing");
        scheduler.runImmediate();
        transport.last().response.complete(new ChatTransport.Response(500, "application/json", "{}"));
        CompletableFuture<LanguageModelResult> warmed =
                model.generate(request("warm", LanguageModelRequest.Intent.DIALOGUE).asPrewarm());
        scheduler.runImmediate();
        transport.last().succeed();
        assertEquals(LanguageModelResult.PREWARMED, warmed.join().reason());
        dialogue("failing again");
        scheduler.runImmediate();
        transport.last().response.complete(new ChatTransport.Response(500, "application/json", "{}"));
        assertEquals(List.of("model_http_error", "model_http_error"), reported);
    }

    @Test
    void zeroQueueCapacityStillAllowsExactlyOneActiveAdmission() {
        start(0, 20, 5);
        CompletableFuture<LanguageModelResult> first = dialogue("first");
        assertUnavailable(dialogue("overflow"), "model_queue_full");
        scheduler.runImmediate();
        assertEquals(List.of("first"), transport.names());
        transport.at(0).succeed();
        assertCompleted(first, "answer");
        dialogue("next");
        scheduler.runImmediate();
        assertEquals(List.of("first", "next"), transport.names());
    }

    @Test
    void dialogueIsFifoButAWaitingSummaryRunsAfterThreeDialogues() {
        dialogue("d1");
        summary("s1");
        dialogue("d2");
        dialogue("d3");
        dialogue("d4");
        summary("s2");
        scheduler.runImmediate();
        for (int index = 0; index < 5; index++) {
            transport.at(index).succeed();
            scheduler.runImmediate();
        }

        assertEquals(List.of("d1", "d2", "d3", "s1", "d4", "s2"), transport.names());
    }

    @Test
    void aNewDialogueCannotPreemptAnActiveSummary() {
        CompletableFuture<LanguageModelResult> active = summary("summary");
        scheduler.runImmediate();
        CompletableFuture<LanguageModelResult> queued = dialogue("dialogue");
        scheduler.runImmediate();
        assertEquals(List.of("summary"), transport.names());
        assertEquals(0, transport.at(0).cancellations);
        assertFalse(active.isDone());
        assertFalse(queued.isDone());

        transport.at(0).succeed();
        scheduler.runImmediate();
        assertEquals(List.of("summary", "dialogue"), transport.names());
    }

    @Test
    void queueDeadlineExpiresOnlyTheQueuedRequest() {
        dialogue("active");
        CompletableFuture<LanguageModelResult> expired = summary("queued");
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(5));
        scheduler.runDueTimers();

        assertUnavailable(expired, "model_deadline_exceeded");
        assertEquals(0, transport.at(0).cancellations);
        transport.at(0).succeed();
        scheduler.runImmediate();
        assertEquals(List.of("active"), transport.names());
    }

    @Test
    void overdueQueueWorkNeverDispatchesEvenWhenItsTimerCallbackIsDelayed() {
        dialogue("active");
        CompletableFuture<LanguageModelResult> expired = summary("queued");
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(6));
        transport.at(0).succeed();
        scheduler.runImmediate();

        assertUnavailable(expired, "model_deadline_exceeded");
        assertEquals(List.of("active"), transport.names());
        scheduler.runDueTimers();
        assertEquals(0, transport.at(0).cancellations);
    }

    @Test
    void transportReceivesOnlyTheTotalDeadlineRemainingAfterQueueTime() {
        start(8, 20, 10);
        dialogue("active");
        CompletableFuture<LanguageModelResult> queued = summary("queued");
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(4));
        transport.at(0).succeed();
        scheduler.runImmediate();

        assertEquals(Duration.ofSeconds(20), transport.at(0).timeout);
        assertEquals(Duration.ofSeconds(16), transport.at(1).timeout);
        scheduler.advance(Duration.ofSeconds(16));
        scheduler.runDueTimers();
        assertUnavailable(queued, "model_deadline_exceeded");
        assertEquals(1, transport.at(1).cancellations);
    }

    @Test
    void expiredActiveResponseCannotWinAgainstADelayedDeadlineCallback() {
        CompletableFuture<LanguageModelResult> active = dialogue("active");
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(20));
        transport.at(0).succeed();

        assertUnavailable(active, "model_deadline_exceeded");
        scheduler.runDueTimers();
        assertUnavailable(active, "model_deadline_exceeded");
    }

    @Test
    void cancellationBeforeDispatchNeverStartsTransport() {
        CompletableFuture<LanguageModelResult> active = dialogue("cancelled");
        assertTrue(active.cancel(false));
        dialogue("replacement");
        scheduler.runImmediate();

        assertTrue(active.isCancelled());
        assertEquals(List.of("replacement"), transport.names());
    }

    @Test
    void rapidCancellationRetainsNeitherDispatchNorDeadlineWork() {
        for (int index = 0; index < 1000; index++) {
            CompletableFuture<LanguageModelResult> request = dialogue("cancelled-" + index);
            assertTrue(request.cancel(false));
            assertEquals(0, scheduler.pendingTasks());
        }
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(30));
        scheduler.runDueTimers();
        assertTrue(transport.sent.isEmpty());

        dialogue("replacement");
        scheduler.runImmediate();
        assertEquals(List.of("replacement"), transport.names());
    }

    @Test
    void queuedCancellationFreesCapacityWithoutCancellingAnExchange() {
        start(1, 20, 5);
        dialogue("active");
        CompletableFuture<LanguageModelResult> queued = summary("cancelled");
        scheduler.runImmediate();
        assertTrue(queued.cancel(false));
        CompletableFuture<LanguageModelResult> replacement = dialogue("replacement");
        assertFalse(replacement.isDone());
        assertEquals(0, transport.at(0).cancellations);

        transport.at(0).succeed();
        scheduler.runImmediate();
        assertEquals(List.of("active", "replacement"), transport.names());
        assertTrue(queued.isCancelled());
    }

    @Test
    void activeCancellationTouchesOnlyItsExchangeAndSuppressesLateCompletion() {
        CompletableFuture<LanguageModelResult> active = dialogue("active");
        CompletableFuture<LanguageModelResult> next = dialogue("next");
        scheduler.runImmediate();
        assertTrue(active.cancel(false));
        assertEquals(1, transport.at(0).cancellations);
        scheduler.runImmediate();
        assertEquals(List.of("active", "next"), transport.names());
        transport.at(0).succeed();
        assertTrue(active.isCancelled());
        assertFalse(next.isDone());
        assertEquals(0, transport.at(1).cancellations);
        transport.at(1).succeed();
        assertCompleted(next, "answer");
    }

    @Test
    void deadlineCancellationSuppressesLateCompletionAndAdmitsLaterWork() {
        CompletableFuture<LanguageModelResult> expired = dialogue("expired");
        scheduler.runImmediate();
        scheduler.advance(Duration.ofSeconds(20));
        scheduler.runDueTimers();
        assertUnavailable(expired, "model_deadline_exceeded");
        assertEquals(1, transport.at(0).cancellations);
        CompletableFuture<LanguageModelResult> next = dialogue("next");
        scheduler.runImmediate();
        transport.at(0).succeed();

        assertUnavailable(expired, "model_deadline_exceeded");
        assertFalse(next.isDone());
        assertEquals(0, transport.at(1).cancellations);
    }

    @Test
    void closeIsIdempotentAndRejectsActiveQueuedAndFutureAdmissions() {
        CompletableFuture<LanguageModelResult> active = dialogue("active");
        CompletableFuture<LanguageModelResult> queuedDialogue = dialogue("queued-dialogue");
        CompletableFuture<LanguageModelResult> queuedSummary = summary("queued-summary");
        scheduler.runImmediate();
        model.close();
        model.close();

        for (CompletableFuture<LanguageModelResult> result : List.of(active, queuedDialogue, queuedSummary,
                dialogue("after-close"))) {
            assertUnavailable(result, "model_closed");
        }
        assertEquals(1, transport.closes);
        assertEquals(1, transport.at(0).cancellations);
        assertTrue(scheduler.isShutdown());
        assertEquals(0, scheduler.pendingTasks());
        transport.at(0).succeed();
        assertUnavailable(active, "model_closed");
        assertEquals(List.of("active"), transport.names());
    }

    @Test
    void closeWinsWhenTransportCompletesDuringThePendingSweep() {
        CompletableFuture<LanguageModelResult> active = dialogue("active");
        CompletableFuture<LanguageModelResult> queued = dialogue("queued");
        scheduler.runImmediate();
        // Closing queued work runs this hook after closed=true, before active work is swept.
        CompletableFuture<Void> completionHook = queued.thenRun(() -> transport.at(0).succeed());

        model.close();

        assertTrue(completionHook.isDone());
        assertFalse(completionHook.isCompletedExceptionally());
        assertUnavailable(active, "model_closed");
        assertUnavailable(queued, "model_closed");
        assertEquals(1, transport.at(0).cancellations);
        assertEquals(1, transport.closes);
        assertEquals(List.of("active"), transport.names());
    }

    @Test
    void successfulResponsesRetainRequestCorrelationAndAcceptJsonCharset() {
        LanguageModelRequest request = request("correlated", LanguageModelRequest.Intent.DIALOGUE);
        CompletableFuture<LanguageModelResult> result = model.generate(request);
        scheduler.runImmediate();
        transport.at(0).response.complete(new ChatTransport.Response(200, "Application/JSON; charset=utf-8", validBody()));

        assertCompleted(result, "answer");
        assertTrue(result.join().matches(request));
        assertEquals(0, transport.at(0).cancellations);
    }

    @Test
    void httpErrorsAreClassifiedWithoutLeakingBodiesOrCredentials() {
        for (int status : List.of(401, 403, 429, 503, 302, 400, 500)) {
            LanguageModelRequest request = request("http-" + status, LanguageModelRequest.Intent.DIALOGUE);
            CompletableFuture<LanguageModelResult> result = model.generate(request);
            scheduler.runImmediate();
            transport.at(transport.sent.size() - 1).response.complete(
                    new ChatTransport.Response(status, "text/plain", "SECRET provider body and credential"));
            String reason = status == 401 || status == 403 ? "model_authentication_failed"
                    : status == 429 ? "model_busy" : "model_http_error";
            assertUnavailable(result, reason);
            assertFalse(result.join().toString().contains("SECRET"));
            VillagerMindContext resident = new VillagerMindContext(request.actorId(), UUID.randomUUID(),
                    "Bob", "farmer", "male", "home", "STANDARD", Optional.empty(),
                    ApiOutcome.UNAVAILABLE, "not_observed");
            LanguageModelResult dialogue = BusyDialogueFallback.apply(request, resident, result.join());
            assertEquals(status == 429 ? LanguageModelResult.Status.BUSY_FALLBACK
                    : LanguageModelResult.Status.UNAVAILABLE, dialogue.status());
            assertEquals(reason, dialogue.reason());
        }
    }

    @Test
    void invalidMetadataAndProtocolFailWithoutLeakingProviderContent() {
        for (ChatTransport.Response response : List.of(
                new ChatTransport.Response(200, "text/html", validBody()),
                new ChatTransport.Response(200, null, validBody()),
                new ChatTransport.Response(200, "application/jsonp", validBody()),
                new ChatTransport.Response(200, "application/json", "SECRET invalid JSON"),
                new ChatTransport.Response(200, "application/json", validBody().replace("test-model", "other-model")),
                new ChatTransport.Response(200, "application/json", null))) {
            CompletableFuture<LanguageModelResult> result = dialogue("invalid");
            scheduler.runImmediate();
            transport.at(transport.sent.size() - 1).response.complete(response);
            assertUnavailable(result, "model_invalid_response");
        }
    }

    @Test
    void thrownSendAndExceptionalCompletionReleaseTheSlotWithGenericErrors() {
        transport.failNextSend = new IllegalStateException("SECRET transport exception");
        CompletableFuture<LanguageModelResult> thrown = dialogue("throws");
        CompletableFuture<LanguageModelResult> next = dialogue("next");
        scheduler.runImmediate();
        assertUnavailable(thrown, "model_transport_failed");
        assertEquals(List.of("next"), transport.names());
        transport.at(0).response.completeExceptionally(new IllegalStateException("SECRET async failure"));
        assertUnavailable(next, "model_transport_failed");
        dialogue("last");
        scheduler.runImmediate();
        assertEquals(List.of("next", "last"), transport.names());
    }

    @Test
    void aThrowingCancellationCannotBlockTheNextAdmission() {
        CompletableFuture<LanguageModelResult> active = dialogue("active");
        dialogue("next");
        scheduler.runImmediate();
        transport.at(0).failCancellation = true;
        assertTrue(active.cancel(false));
        scheduler.runImmediate();

        assertEquals(1, transport.at(0).cancellations);
        assertEquals(List.of("active", "next"), transport.names());
    }

    private void start(int capacity, int totalSeconds, int queueSeconds) {
        start(1, capacity, totalSeconds, queueSeconds);
    }

    private void start(int concurrent, int capacity, int totalSeconds, int queueSeconds) {
        if (model != null) {
            model.close();
        }
        scheduler = new ManualChatScheduler();
        transport = new FakeTransport();
        ChatAdmissionLimits limits = new ChatAdmissionLimits(concurrent, capacity,
                Duration.ofSeconds(totalSeconds), Duration.ofSeconds(queueSeconds));
        LocalChatSettings settings = new LocalChatSettings(URI.create("http://127.0.0.1:8080/v1/chat/completions"),
                MODEL, "test-credential", new ChatAdmissionLimits(1, 0, Duration.ofSeconds(totalSeconds),
                        Duration.ofSeconds(queueSeconds)), 128, 64, Duration.ofSeconds(1), 4096);
        model = new BoundedChatLanguageModel(transport, settings.protocol(), limits, reported::add, scheduler, scheduler);
    }

    private CompletableFuture<LanguageModelResult> dialogue(String name) {
        return model.generate(request(name, LanguageModelRequest.Intent.DIALOGUE));
    }

    private CompletableFuture<LanguageModelResult> summary(String name) {
        return model.generate(request(name, LanguageModelRequest.Intent.MEMORY_SUMMARY));
    }

    private static LanguageModelRequest request(String name, LanguageModelRequest.Intent intent) {
        return new LanguageModelRequest(UUID.randomUUID(), UUID.randomUUID(), intent, "", "", name, 128);
    }

    private static String validBody() {
        return "{\"model\":\"test-model\",\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
                + "\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"text\\\":\\\"answer\\\"}\"}}]}";
    }

    private static void assertCompleted(CompletableFuture<LanguageModelResult> result, String text) {
        assertTrue(result.isDone(), "Completion must not require real time or a worker.");
        assertEquals(LanguageModelResult.Status.COMPLETED, result.join().status());
        assertEquals(text, result.join().text());
    }

    private static void assertUnavailable(CompletableFuture<LanguageModelResult> result, String reason) {
        assertTrue(result.isDone(), "Failure must not require real time or a worker.");
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.join().status());
        assertEquals("", result.join().text());
        assertEquals(reason, result.join().reason());
    }

    /** Records per-request ownership without opening HTTP connections or cancelling peer exchanges. */
    private static final class FakeTransport implements ChatTransport {
        private final List<FakeExchange> sent = new ArrayList<>();
        private RuntimeException failNextSend;
        private int closes;

        @Override
        public Exchange send(String body, Duration timeout) {
            if (failNextSend != null) {
                RuntimeException failure = failNextSend;
                failNextSend = null;
                throw failure;
            }
            JsonObject request = JsonParser.parseString(body).getAsJsonObject();
            String source = request.getAsJsonArray("messages").get(1).getAsJsonObject().get("content").getAsString();
            String name = JsonParser.parseString(source).getAsJsonObject().get("input").getAsString();
            FakeExchange exchange = new FakeExchange(name, timeout);
            sent.add(exchange);
            return exchange;
        }

        @Override
        public void close() {
            closes++;
        }

        private FakeExchange at(int index) {
            return sent.get(index);
        }

        private FakeExchange last() {
            return sent.getLast();
        }

        private List<String> names() {
            return sent.stream().map(exchange -> exchange.name).toList();
        }
    }

    /** Leaves completion independently controllable after cancel to simulate a late remote result. */
    private static final class FakeExchange implements ChatTransport.Exchange {
        private final String name;
        private final Duration timeout;
        private final CompletableFuture<ChatTransport.Response> response = new CompletableFuture<>();
        private int cancellations;
        private boolean failCancellation;

        private FakeExchange(String name, Duration timeout) {
            this.name = name;
            this.timeout = timeout;
        }

        @Override
        public CompletableFuture<ChatTransport.Response> completion() {
            return response;
        }

        @Override
        public void cancel() {
            cancellations++;
            if (failCancellation) {
                throw new IllegalStateException("SECRET cancellation failure");
            }
        }

        private void succeed() {
            response.complete(new ChatTransport.Response(200, "application/json", validBody()));
        }
    }
}
