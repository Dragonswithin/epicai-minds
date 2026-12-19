package ai.epic.minds.llm;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Submits one serialized chat request without owning model policy or scheduling.
 *
 * <p>The provider owns request encoding, admission, deadlines, and interpretation of
 * the complete response. Implementations perform asynchronous transport only and
 * must support cancellation of an owned exchange. Cancellation is a local signal;
 * it does not prove that the remote side has finished cleanup or stopped charging. Closing a
 * transport stops new admissions and cancels owned work without blocking the caller.
 */
public interface ChatTransport extends AutoCloseable {
    /** Starts one request with the remaining positive end-to-end deadline. */
    Exchange send(String requestBody, Duration timeout);

    @Override
    default void close() {}

    /** A submitted request whose completion includes the entire bounded response body. */
    interface Exchange {
        CompletableFuture<Response> completion();

        /** Requests transport cancellation without calling any administrative endpoint. */
        void cancel();
    }

    /** Uninterpreted HTTP metadata and decoded body for the provider's protocol validation. */
    record Response(int statusCode, String contentType, String body) {}
}
