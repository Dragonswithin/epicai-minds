package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.IngestionCursorStore.Gap;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.PlayerDealRecord;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The durable-memory operations {@link CoreEventIngestion} needs, implemented by
 * {@code DetachedMind}, the part of {@code ActorMindService} that holds no conversation, over the
 * service's {@code DurableActorMemory}.
 *
 * <p>Every future completes on the storage worker or fails. A closed service fails new calls.
 * Observation writes take an explicit character and no binding token, so ingestion never
 * replaces or cancels a dialogue binding. An observation about a player is stored with that
 * player and a topic, so a resident's own rule for what it tells one player of another covers
 * what happened as well as what was said.
 */
public interface ObservedMemoryPort {
    /**
     * Commits one attributed observation; replays of the same source are duplicates.
     *
     * @param aboutPlayer the player the line is about, when it is about one
     * @param topic the line's subject as one lowercase word, present exactly when a player is
     */
    CompletableFuture<MemoryWriteResult> rememberObserved(
            UUID actorId, UUID characterId, ActorMemorySource source, String summary, Optional<UUID> aboutPlayer,
            Optional<String> topic);

    /** Retains exact physical player-exchange facts; no proposal or debt is admitted here. */
    CompletableFuture<MemoryWriteResult> rememberDeal(PlayerDealRecord deal);

    /** Loads the consumer's last saved cursor. */
    CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId);

    /** Unsupported coverage storage must never acknowledge a gap by saving a normal cursor. */
    default CompletableFuture<Void> saveCursorWithGaps(String consumerId, IngestionCursor cursor,
            Set<Gap> gaps) {
        return CompletableFuture.failedFuture(new IllegalStateException("Private receipt coverage storage unavailable."));
    }

    /** Saves the consumer's cursor after the writes it covers have completed. */
    CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor);
}
