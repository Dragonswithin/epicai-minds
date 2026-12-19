package ai.epic.minds.memory;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Private memory correlation only. Villagers owns approval, payment and the original physical request. */
public interface PaidTalkOfferStore {
    enum Phase { PREPARED, SUBMITTING, REQUESTED, RECEIPT_DUE, ACKNOWLEDGED, NO_TRANSFER, REVIEW }
    enum Prepared { STORED, DUPLICATE, CONFLICT, BLOCKED }

    /**
     * Immutable context saved before an owner's approval can be shown; no item balance or account name.
     * offeredAt is the latest stored-fact timestamp on offer (its private knowledge cutoff), not recovery/display time.
     */
    record Offer(UUID offerId, UUID actorId, UUID characterId, UUID bodyId, UUID buyerId, UUID aboutId,
                 String givenName, int emeralds, Instant offeredAt, Instant expiresAt) {
        public Offer {
            Objects.requireNonNull(offerId); Objects.requireNonNull(actorId); Objects.requireNonNull(characterId);
            Objects.requireNonNull(bodyId); Objects.requireNonNull(buyerId); Objects.requireNonNull(aboutId);
            Objects.requireNonNull(givenName); Objects.requireNonNull(offeredAt); Objects.requireNonNull(expiresAt);
            if (givenName.isBlank() || givenName.length() > 128 || givenName.chars().anyMatch(Character::isISOControl)
                    || emeralds < 1 || !expiresAt.isAfter(offeredAt)) {
                throw new IllegalArgumentException("Paid information needs bounded exact name/price/time context.");
            }
        }
    }

    /** completedAt is the first durable observation of an actual completed owner request, never a guessed payment. */
    record Pending(Offer offer, Phase phase, Optional<UUID> requestId, Optional<Instant> completedAt) {
        public Pending {
            Objects.requireNonNull(offer); Objects.requireNonNull(phase);
            Objects.requireNonNull(requestId); Objects.requireNonNull(completedAt);
        }
    }

    Prepared prepare(Offer offer) throws SQLException;
    /** An acknowledged compare-and-set is required before calling decide on the original owner offer. */
    boolean begin(Offer exact) throws SQLException;
    /** Exact owner admission, not physical payment. Lost replies recover through the original owner offer id. */
    void bindRequest(Offer exact, UUID requestId) throws SQLException;
    /** Only the owner's definite no-transfer verdict may release this correlation; expiry alone never does. */
    void noTransfer(Offer exact) throws SQLException;
    void review(Offer exact) throws SQLException;
    /** Actual original request completion; repeated reads retain the first timestamp for stable memory-source replay. */
    Pending completed(Offer exact, UUID requestId, Instant observedAt) throws SQLException;
    /** Called only after the existing character-memory receipt returns ACCEPTED/DUPLICATE. */
    void acknowledge(Offer exact, UUID requestId, Instant completedAt) throws SQLException;
    Optional<Pending> get(UUID offerId) throws SQLException;
    List<Pending> pending(int limit, int offset) throws SQLException;
    /** Unknown/failed SQL is not false: callers must suppress resale when this read is unavailable. */
    boolean unresolved(UUID characterId, UUID buyerId, UUID aboutId) throws SQLException;
    boolean unresolved(UUID characterId, UUID buyerId) throws SQLException;
}
