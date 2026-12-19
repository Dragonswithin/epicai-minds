package ai.epic.minds.llm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Owns asynchronous JDK HTTP exchanges to one provider's validated {@link ChatEndpoint}.
 *
 * <p>Construction creates a client without sending traffic. Requests use HTTP/1.1,
 * an explicit direct connection policy, no redirects, and no application retries.
 * The provider owns scheduling and JSON interpretation; this owner sends the endpoint's
 * headers and supplies request deadlines, bounded response bytes, and strict UTF-8 decoding.
 * Neither response data nor credentials are included in transport failure messages.
 *
 * <p>Submission and shutdown admission are serialized; callbacks run outside that
 * lifecycle lock. Completion covers the full body. Cancellation reaches the actual
 * JDK exchange future but cannot establish remote cleanup completion. Closing cancels
 * owned exchanges and invokes nonblocking {@link HttpClient#shutdownNow()}, never
 * waiting on network work and never calling a shared administrative endpoint.
 */
public final class JdkChatTransport implements ChatTransport {
    private final HttpClient client;
    private final ChatEndpoint endpoint;
    private final Set<ActiveExchange> active = new HashSet<>();
    private boolean closed;

    public JdkChatTransport(ChatEndpoint endpoint) {
        this(newClient(endpoint), endpoint);
    }

    JdkChatTransport(HttpClient client, ChatEndpoint endpoint) {
        this.client = Objects.requireNonNull(client, "client");
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
    }

    private static HttpClient newClient(ChatEndpoint endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(new DirectProxySelector())
                .connectTimeout(endpoint.connectTimeout())
                .build();
    }

    @Override
    public Exchange send(String requestBody, Duration timeout) {
        Objects.requireNonNull(requestBody, "requestBody");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Chat request deadline must be positive.");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint.uri())
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", "application/json")
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));
        endpoint.headers().forEach(builder::header);
        HttpRequest request = builder.build();
        ActiveExchange exchange = new ActiveExchange();
        CompletableFuture<HttpResponse<String>> submitted;
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Chat transport is closed.");
            }
            try {
                submitted = client.sendAsync(request,
                        ignored -> new BoundedBodySubscriber(endpoint.maxResponseBytes()));
                exchange.submitted = Objects.requireNonNull(submitted);
                active.add(exchange);
            } catch (RuntimeException failure) {
                exchange.completion.completeExceptionally(transportFailure());
                return exchange;
            }
        }
        submitted.whenComplete((response, failure) -> finish(exchange, response, failure));
        return exchange;
    }

    private void finish(ActiveExchange exchange, HttpResponse<String> response, Throwable failure) {
        if (failure != null) {
            if (exchange.submitted.isCancelled()) {
                exchange.completion.cancel(false);
            } else {
                exchange.completion.completeExceptionally(transportFailure());
            }
        } else {
            try {
                exchange.completion.complete(new Response(response.statusCode(),
                        response.headers().firstValue("Content-Type").orElse(""), response.body()));
            } catch (RuntimeException invalidResponse) {
                exchange.completion.completeExceptionally(transportFailure());
            }
        }
        synchronized (this) {
            active.remove(exchange);
        }
    }

    @Override
    public void close() {
        List<ActiveExchange> pending;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            pending = List.copyOf(active);
            active.clear();
        }
        for (ActiveExchange exchange : pending) {
            exchange.cancel();
        }
        client.shutdownNow();
    }

    private static IOException transportFailure() {
        return new IOException("Chat exchange failed.");
    }

    /** Keeps the exposed cancellation signal connected to the original JDK request future. */
    private static final class ActiveExchange implements Exchange {
        private final CompletableFuture<Response> completion = new CompletableFuture<>();
        private volatile CompletableFuture<HttpResponse<String>> submitted;

        private ActiveExchange() {
            completion.whenComplete((response, failure) -> {
                if (completion.isCancelled()) {
                    CompletableFuture<HttpResponse<String>> current = submitted;
                    if (current != null) {
                        current.cancel(true);
                    }
                }
            });
        }

        @Override
        public CompletableFuture<Response> completion() {
            return completion;
        }

        @Override
        public void cancel() {
            completion.cancel(false);
            CompletableFuture<HttpResponse<String>> current = submitted;
            if (current != null) {
                current.cancel(true);
            }
        }
    }

    /** Ignores machine-wide proxy settings so a provider credential never takes a proxy route. */
    private static final class DirectProxySelector extends ProxySelector {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, IOException failure) {}
    }

    /** Collects at most the configured number of wire bytes before strict UTF-8 decoding. */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxBytes;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean terminal;

        private BoundedBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<String> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription incoming) {
            boolean rejected;
            synchronized (this) {
                rejected = subscription != null || terminal;
                if (!rejected) {
                    subscription = incoming;
                }
            }
            if (rejected) {
                incoming.cancel();
            } else {
                incoming.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            Flow.Subscription toCancel = null;
            boolean overflow = false;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                int available = maxBytes - bytes.size();
                for (ByteBuffer buffer : buffers) {
                    if (buffer.remaining() > available) {
                        overflow = true;
                        terminal = true;
                        toCancel = subscription;
                        break;
                    }
                    available -= buffer.remaining();
                }
                if (!overflow) {
                    for (ByteBuffer buffer : buffers) {
                        byte[] chunk = new byte[buffer.remaining()];
                        buffer.get(chunk);
                        bytes.writeBytes(chunk);
                    }
                }
            }
            if (overflow) {
                if (toCancel != null) {
                    toCancel.cancel();
                }
                body.completeExceptionally(new IOException("Chat response exceeds byte limit."));
            }
        }

        @Override
        public void onError(Throwable failure) {
            synchronized (this) {
                if (terminal) {
                    return;
                }
                terminal = true;
            }
            body.completeExceptionally(transportFailure());
        }

        @Override
        public void onComplete() {
            byte[] received;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                terminal = true;
                received = bytes.toByteArray();
            }
            try {
                String decoded = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(received)).toString();
                body.complete(decoded);
            } catch (CharacterCodingException invalidEncoding) {
                body.completeExceptionally(new IOException("Chat response is not valid UTF-8."));
            }
        }
    }
}
