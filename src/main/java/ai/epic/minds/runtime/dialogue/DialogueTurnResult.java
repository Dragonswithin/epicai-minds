package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import java.util.Optional;

/**
 * Reports server-accepted dialogue publication separately from failed or cancelled admission.
 * A receipt is ephemeral evidence of an accepted send, not durable delivery or memory-commit
 * proof. Busy fallback remains distinct from model text. Diagnostics contain codes, not prompts.
 */
public record DialogueTurnResult(Status status, String reason, Optional<PublishedDialogue> receipt) {
    public DialogueTurnResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(receipt, "receipt");
        boolean published = status == Status.PUBLISHED || status == Status.BUSY_FALLBACK;
        if (receipt.isPresent() != published || reason.length() > 128 || reason.isBlank()) {
            throw new IllegalArgumentException("Dialogue outcome requires consistent bounded evidence.");
        }
    }

    /** Busy text is published dialogue but never triggers automatic summary generation. */
    public enum Status { PUBLISHED, BUSY_FALLBACK, UNAVAILABLE, CANCELLED }
}
