package ai.epic.minds.llm;

import java.util.concurrent.CompletableFuture;

/**
 * Optional asynchronous generation boundary for actor dialogue and memory proposals.
 *
 * <p>Submission must return without waiting for inference, network, or a worker
 * queue. Implementations must bound admitted work, honor the request's output
 * ceiling, and preserve request correlation; they must not read or mutate live
 * Paper entities. Completion can occur on any thread. Callers own publication,
 * memory persistence, and rejecting output from a superseded actor/session.
 *
 * <p>Each returned future belongs to that submission. Cancellation suppresses its
 * completion; a provider must also release its queued work or terminate its
 * transport. Cancellation alone does not prove a remote worker stopped. This
 * contract chooses no runtime, launches no model, and supplies no hosted fallback.
 * The lifecycle owner closes the provider after stopping admission; close must cancel
 * owned work and release transport resources without waiting on Paper's server thread.
 */
@FunctionalInterface
public interface LanguageModel extends AutoCloseable {
    CompletableFuture<LanguageModelResult> generate(LanguageModelRequest request);

    /** Stateless implementations need no cleanup; resource-owning providers override this. */
    @Override
    default void close() {
    }
}
