package ai.epic.minds.llm;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Bounded, correlated model completion, explicit busy fallback, or unavailability.
 *
 * <p>Generated text is a dialogue or memory proposal only. Callers must verify the
 * actor, request, and intent with {@link #matches(LanguageModelRequest)}, then
 * apply their own freshness, memory provenance, and publication rules. A completed dialogue
 * reply may also carry {@link #action}, the character's own words for something it wants to do;
 * that is a proposal for the caller to resolve and for the behavior owner to veto, never an
 * executed movement, inventory operation or tool call.
 * Unavailability contains a diagnostic reason and no fabricated generated text. A busy fallback
 * contains a separately labelled canned dialogue proposal and the original busy reason; it must
 * never be represented as model-generated text or committed as an observed event by itself.
 * All character limits count Java UTF-16 code units.
 *
 * <p>{@link #usage} says what the provider request cost, whatever the status: a truncated or
 * refused reply is unavailable and still billed, and a request that timed out has an unknown
 * cost. It defaults to {@link ModelUsage#NONE}, which is right for a result no provider produced.
 */
public record LanguageModelResult(
        UUID actorId,
        UUID requestId,
        LanguageModelRequest.Intent intent,
        Status status,
        String text,
        String reason,
        ModelUsage usage,
        Optional<ProposedAction> action
) {
    public static final int MAX_TEXT_CHARACTERS = 32_768;
    public static final int MAX_REASON_CHARACTERS = 512;
    /**
     * The reason of a cache pre-warm that reached the provider ({@link LanguageModelRequest#prewarm}):
     * the prompt was read into the provider's cache and there is no reply to use. It is the expected
     * end of a pre-warm, not a failure, so nothing reports it as one.
     */
    public static final String PREWARMED = "model_cache_prewarmed";

    public LanguageModelResult {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(action, "action");
        if (action.isPresent() && (status != Status.COMPLETED || intent != LanguageModelRequest.Intent.DIALOGUE)) {
            throw new IllegalArgumentException("Only a completed dialogue reply proposes an action.");
        }
        if (text.length() > MAX_TEXT_CHARACTERS || reason.length() > MAX_REASON_CHARACTERS) {
            throw new IllegalArgumentException("Language-model result exceeds the character budget.");
        }
        if (status == Status.COMPLETED && (text.isBlank() || !reason.isEmpty())) {
            throw new IllegalArgumentException("Completed output requires text and no unavailable reason.");
        }
        if (status == Status.UNAVAILABLE && (!text.isEmpty() || reason.isBlank())) {
            throw new IllegalArgumentException("Unavailable output requires a reason and no generated text.");
        }
        if (status == Status.BUSY_FALLBACK && (intent != LanguageModelRequest.Intent.DIALOGUE || text.isBlank()
                || !("model_queue_full".equals(reason) || "model_busy".equals(reason)))) {
            throw new IllegalArgumentException("Busy fallback requires dialogue text and an explicit model-busy reason.");
        }
    }

    /** A result no provider request produced, with {@link ModelUsage#NONE}. */
    public LanguageModelResult(UUID actorId, UUID requestId, LanguageModelRequest.Intent intent, Status status,
                               String text, String reason) {
        this(actorId, requestId, intent, status, text, reason, ModelUsage.NONE, Optional.empty());
    }

    /** A result that proposes no action. */
    public LanguageModelResult(UUID actorId, UUID requestId, LanguageModelRequest.Intent intent, Status status,
                               String text, String reason, ModelUsage usage) {
        this(actorId, requestId, intent, status, text, reason, usage, Optional.empty());
    }

    public static LanguageModelResult completed(LanguageModelRequest request, String text) {
        Objects.requireNonNull(request, "request");
        return new LanguageModelResult(
                request.actorId(), request.requestId(), request.intent(), Status.COMPLETED, text, "");
    }

    /** A completed dialogue reply with the action it proposes, if any. */
    public static LanguageModelResult completed(LanguageModelRequest request, String text,
                                                Optional<ProposedAction> action) {
        Objects.requireNonNull(request, "request");
        return new LanguageModelResult(request.actorId(), request.requestId(), request.intent(), Status.COMPLETED,
                text, "", ModelUsage.NONE, action);
    }

    public static LanguageModelResult unavailable(LanguageModelRequest request, String reason) {
        Objects.requireNonNull(request, "request");
        return new LanguageModelResult(
                request.actorId(), request.requestId(), request.intent(), Status.UNAVAILABLE, "", reason);
    }

    /** Creates labelled dialogue waiting text only for the queue-full or model-busy reason. */
    public static LanguageModelResult busyFallback(LanguageModelRequest request, String text, String reason) {
        Objects.requireNonNull(request, "request");
        return new LanguageModelResult(
                request.actorId(), request.requestId(), request.intent(), Status.BUSY_FALLBACK, text, reason);
    }

    /** The same outcome with the provider request's usage. */
    public LanguageModelResult withUsage(ModelUsage measured) {
        return new LanguageModelResult(actorId, requestId, intent, status, text, reason, measured, action);
    }

    public boolean matches(LanguageModelRequest request) {
        return request != null
                && actorId.equals(request.actorId())
                && requestId.equals(request.requestId())
                && intent == request.intent();
    }

    /** Distinguishes model-generated output, canned busy text, and failures without output. */
    public enum Status {
        COMPLETED,
        BUSY_FALLBACK,
        UNAVAILABLE
    }
}
