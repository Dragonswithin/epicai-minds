package ai.epic.minds.llm;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Default generation boundary until {@code inference.mode} selects a provider.
 *
 * <p>Every request completes immediately with correlated unavailability and no
 * generated dialogue or memory. This stateless implementation owns no executor,
 * transport, model process, queue, or persistent state and needs no shutdown.
 * It is safe to call from any thread, including Paper's main thread.
 */
public final class DisabledLanguageModel implements LanguageModel {
    @Override
    public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest request) {
        Objects.requireNonNull(request, "request");
        return CompletableFuture.completedFuture(LanguageModelResult.unavailable(
                request,
                "Language-model inference is disabled pending provider qualification and explicit configuration."));
    }
}
