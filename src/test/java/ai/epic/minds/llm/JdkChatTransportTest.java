package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

/**
 * Exercises chat transport ownership without sockets, endpoints, workers, or model processes.
 *
 * <p>A fake JDK client drives the actual response body handler and exposes the original
 * submission future. Tests cover wire-byte bounds, split Unicode, sanitized failures,
 * cancellation propagation, and concurrent shutdown admission. The default client is
 * constructed only to inspect its configuration and is shut down without sending traffic.
 */
final class JdkChatTransportTest {
    private static final Duration REMAINING = Duration.ofMillis(1_250);

    @Test
    void defaultClientIsDirectHttp11WithoutRedirectsOrConstructionTraffic() throws Exception {
        try (JdkChatTransport transport = new JdkChatTransport(settings())) {
            Field field = JdkChatTransport.class.getDeclaredField("client");
            field.setAccessible(true);
            HttpClient client = (HttpClient) field.get(transport);
            assertEquals(HttpClient.Version.HTTP_1_1, client.version());
            assertEquals(HttpClient.Redirect.NEVER, client.followRedirects());
            assertEquals(Optional.of(settings().connectTimeout()), client.connectTimeout());
            assertEquals(List.of(Proxy.NO_PROXY), client.proxy().orElseThrow().select(settings().uri()));
        }
    }

    @Test
    void sendsOneAuthenticatedUtf8PostWithRemainingDeadlineAndFullBodyCompletion() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            assertTrue(client.pending.isEmpty());
            ChatTransport.Exchange exchange = transport.send("{\"text\":\"English\"}", REMAINING);
            Pending sent = client.pending.getFirst();
            HttpRequest request = sent.request();
            assertEquals(settings().uri(), request.uri());
            assertEquals("POST", request.method());
            assertEquals(Optional.of(REMAINING), request.timeout());
            assertEquals("Bearer test-key", request.headers().firstValue("Authorization").orElseThrow());
            assertEquals("application/json; charset=UTF-8",
                    request.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("application/json", request.headers().firstValue("Accept").orElseThrow());
            HttpResponse.BodySubscriber<String> published = HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
                @Override public void onSubscribe(Flow.Subscription subscription) { published.onSubscribe(subscription); }
                @Override public void onNext(ByteBuffer item) { published.onNext(List.of(item)); }
                @Override public void onError(Throwable failure) { published.onError(failure); }
                @Override public void onComplete() { published.onComplete(); }
            });
            assertEquals("{\"text\":\"English\"}", published.getBody().toCompletableFuture().join());
            assertFalse(exchange.completion().isDone());

            sent.subscriber().onNext(List.of(ByteBuffer.wrap("reply".getBytes(StandardCharsets.UTF_8))));
            assertFalse(exchange.completion().isDone());
            sent.subscriber().onComplete();

            assertEquals(new ChatTransport.Response(200, "application/json", "reply"), exchange.completion().join());
            assertEquals(1, client.pending.size());
        }
    }

    @Test
    void acceptsExactByteLimitAndEnglishPunctuationSplitAcrossNetworkChunks() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange exchange = transport.send("{}", REMAINING);
            Pending sent = client.pending.getFirst();
            byte[] punctuation = "\u2014".getBytes(StandardCharsets.UTF_8);
            sent.subscriber().onNext(List.of(ByteBuffer.wrap(new byte[] {punctuation[0]})));
            sent.subscriber().onNext(List.of(ByteBuffer.wrap(new byte[] {punctuation[1], punctuation[2]}),
                    ByteBuffer.wrap("a".repeat(1021).getBytes(StandardCharsets.UTF_8))));
            sent.subscriber().onComplete();

            assertEquals("\u2014" + "a".repeat(1021), exchange.completion().join().body());
            assertFalse(sent.subscription().cancelled);
        }
    }

    @Test
    void rejectsCumulativeOverflowAndCancelsTheBodySubscriptionWithoutRetry() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange exchange = transport.send("{}", REMAINING);
            Pending sent = client.pending.getFirst();
            sent.subscriber().onNext(List.of(ByteBuffer.wrap(new byte[1020])));
            sent.subscriber().onNext(List.of(ByteBuffer.wrap(new byte[2]), ByteBuffer.wrap(new byte[3])));
            sent.subscriber().onComplete();

            assertTrue(sent.subscription().cancelled);
            assertSanitizedFailure(exchange);
            assertEquals(1, client.pending.size());
        }
    }

    @Test
    void oversizedFirstChunkFailsWithoutConsumingItsBuffer() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange exchange = transport.send("{}", REMAINING);
            ByteBuffer oversized = ByteBuffer.wrap(new byte[1025]);
            Pending sent = client.pending.getFirst();
            sent.subscriber().onNext(List.of(oversized));

            assertEquals(0, oversized.position());
            assertTrue(sent.subscription().cancelled);
            assertSanitizedFailure(exchange);
        }
    }

    @Test
    void rejectsMalformedAndIncompleteUtf8InsteadOfReplacingIt() {
        for (byte[] invalid : List.of(new byte[] {(byte) 0xc3, 0x28}, new byte[] {(byte) 0xe9})) {
            FakeHttpClient client = new FakeHttpClient();
            try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
                ChatTransport.Exchange exchange = transport.send("{}", REMAINING);
                Pending sent = client.pending.getFirst();
                sent.subscriber().onNext(List.of(ByteBuffer.wrap(invalid)));
                sent.subscriber().onComplete();
                assertSanitizedFailure(exchange);
            }
        }
    }

    @Test
    void preservesHttpMetadataForProviderValidationWithoutRetryingOrFollowingIt() {
        FakeHttpClient client = new FakeHttpClient();
        client.status = 302;
        client.contentType = "text/html";
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange exchange = transport.send("{}", REMAINING);
            client.pending.getFirst().subscriber().onComplete();
            assertEquals(new ChatTransport.Response(302, "text/html", ""), exchange.completion().join());
            assertEquals(1, client.pending.size());
        }
    }

    @Test
    void explicitAndFutureCancellationReachOriginalJdkFuture() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange explicit = transport.send("{}", REMAINING);
            explicit.cancel();
            assertTrue(explicit.completion().isCancelled());
            assertTrue(client.pending.get(0).response().isCancelled());
            assertTrue(client.pending.get(0).response().mayInterrupt);

            ChatTransport.Exchange throughFuture = transport.send("{}", REMAINING);
            throughFuture.completion().cancel(false);
            assertTrue(client.pending.get(1).response().isCancelled());
            assertTrue(client.pending.get(1).response().mayInterrupt);
        }
    }

    @Test
    void failuresNeverExposeCredentialOrBodyFromUnderlyingException() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            ChatTransport.Exchange exchange = transport.send("private prompt", REMAINING);
            client.pending.getFirst().subscriber().onError(new IOException("test-key private reply"));
            assertSanitizedFailure(exchange);

            client.submissionFailure = new IllegalStateException("test-key private prompt");
            assertSanitizedFailure(transport.send("private prompt", REMAINING));
        }
    }

    @Test
    void closeCancelsOwnedExchangesOnceAndRejectsFurtherSubmission() {
        FakeHttpClient client = new FakeHttpClient();
        JdkChatTransport transport = new JdkChatTransport(client, settings());
        ChatTransport.Exchange first = transport.send("{}", REMAINING);
        ChatTransport.Exchange second = transport.send("{}", REMAINING);
        transport.close();
        transport.close();

        assertTrue(first.completion().isCancelled());
        assertTrue(second.completion().isCancelled());
        assertTrue(client.pending.stream().allMatch(sent -> sent.response().isCancelled()));
        assertEquals(1, client.shutdownCalls);
        assertThrows(IllegalStateException.class, () -> transport.send("{}", REMAINING));
        assertEquals(2, client.pending.size());
    }

    @Test
    void shutdownCannotMissAnExchangeBeingSubmittedConcurrently() throws Exception {
        FakeHttpClient client = new FakeHttpClient();
        CountDownLatch submitting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        client.beforeSubmission = () -> {
            submitting.countDown();
            await(release);
        };
        JdkChatTransport transport = new JdkChatTransport(client, settings());
        CompletableFuture<ChatTransport.Exchange> submission = CompletableFuture.supplyAsync(
                () -> transport.send("{}", REMAINING));
        try {
            assertTrue(submitting.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> shutdown = CompletableFuture.runAsync(transport::close);
            release.countDown();
            ChatTransport.Exchange exchange = submission.get(5, TimeUnit.SECONDS);
            shutdown.get(5, TimeUnit.SECONDS);

            assertTrue(exchange.completion().isCancelled());
            assertTrue(client.pending.getFirst().response().isCancelled());
            assertEquals(1, client.shutdownCalls);
        } finally {
            release.countDown();
            transport.close();
        }
    }

    @Test
    void invalidDeadlineDoesNotSubmit() {
        FakeHttpClient client = new FakeHttpClient();
        try (JdkChatTransport transport = new JdkChatTransport(client, settings())) {
            assertThrows(IllegalArgumentException.class, () -> transport.send("{}", Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () -> transport.send("{}", Duration.ofNanos(-1)));
            assertTrue(client.pending.isEmpty());
        }
    }

    private static void assertSanitizedFailure(ChatTransport.Exchange exchange) {
        CompletionException failure = assertThrows(CompletionException.class, () -> exchange.completion().join());
        assertEquals("Chat exchange failed.", failure.getCause().getMessage());
        assertNull(failure.getCause().getCause());
    }

    private static ChatEndpoint settings() {
        return new ChatEndpoint(URI.create("http://127.0.0.1:8080/v1/chat/completions"),
                Map.of("Authorization", "Bearer test-key"), Duration.ofSeconds(2), 1024);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for test coordination.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test coordination interrupted.", interrupted);
        }
    }

    /** Captures submission and drives the production body handler entirely in memory. */
    private static final class FakeHttpClient extends HttpClient {
        private final List<Pending> pending = new ArrayList<>();
        private int status = 200;
        private String contentType = "application/json";
        private int shutdownCalls;
        private RuntimeException submissionFailure;
        private Runnable beforeSubmission = () -> {};

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            beforeSubmission.run();
            if (submissionFailure != null) {
                throw submissionFailure;
            }
            HttpHeaders headers = HttpHeaders.of(Map.of("Content-Type", List.of(contentType)), (key, value) -> true);
            ResponseInfo info = new ResponseInfo(status, headers);
            HttpResponse.BodySubscriber<T> subscriber = handler.apply(info);
            TrackingFuture<HttpResponse<T>> response = new TrackingFuture<>();
            Subscription subscription = new Subscription();
            pending.add(new Pending(request, subscriber, response, subscription));
            subscriber.getBody().whenComplete((body, failure) -> {
                if (failure == null) {
                    response.complete(new FakeResponse<>(info.statusCode(), request, headers, body));
                } else {
                    response.completeExceptionally(failure);
                }
            });
            subscriber.onSubscribe(subscription);
            return response;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushHandler) {
            throw new AssertionError("Push requests are not part of chat transport.");
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new AssertionError("Blocking requests are not part of chat transport.");
        }

        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new AssertionError("No TLS in fake client."); }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public void shutdownNow() { shutdownCalls++; }
    }

    /** Associates an in-memory body stream with the exact original JDK submission future. */
    private record Pending(HttpRequest request, HttpResponse.BodySubscriber<?> subscriber,
                           TrackingFuture<?> response, Subscription subscription) {}

    /** Records whether cancellation requested interruption without invoking network cancellation. */
    private static final class TrackingFuture<T> extends CompletableFuture<T> {
        private boolean mayInterrupt;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            mayInterrupt |= mayInterruptIfRunning;
            return super.cancel(mayInterruptIfRunning);
        }
    }

    /** Supplies HTTP metadata to the production handler without receiving headers from a server. */
    private record ResponseInfo(int statusCode, HttpHeaders headers) implements HttpResponse.ResponseInfo {
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    /** Carries an entirely collected fake response body into normal transport completion. */
    private record FakeResponse<T>(int statusCode, HttpRequest request, HttpHeaders headers, T body)
            implements HttpResponse<T> {
        @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    /** Tracks subscription cancellation; the test controls when byte chunks arrive. */
    private static final class Subscription implements Flow.Subscription {
        private boolean cancelled;

        @Override public void request(long count) {}
        @Override public void cancel() { cancelled = true; }
    }
}
