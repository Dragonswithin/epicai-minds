package ai.epic.minds.runtime;

import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.IngestionCursorStore.Gap;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.minds.memory.PlayerMeeting;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.dialogue.ObservedBodyContext;
import ai.epic.minds.runtime.ingest.ObservedMemoryPort;
import ai.epic.minds.runtime.village.VillageTalk;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * What {@link ActorMindService} does for a caller that holds no conversation with a character:
 * a request made outside any conversation, the read of what a resident's body senses, and the
 * memory reads and writes of a character the caller has already attributed.
 *
 * <p>Its callers are {@code CoreEventIngestion} (as the {@link ObservedMemoryPort}), a talk between
 * two residents (as {@link VillageTalk.Mind}), the conversation memory writer (its request and
 * {@link #rememberConversation}), and the sheet writer and the village namer (their requests). None
 * of it takes, checks or touches a memory binding, so no talk that opens or ends can drop its work;
 * the caller decides whether an answer still applies when it arrives.
 *
 * <p>It is a part of its {@link ActorMindService}, made by it and never alone, and shares its
 * lifecycle: the same provider, memory owner and {@link InferenceBudget}, the same
 * {@code maxPendingRequests} total (a request here and a bound one take places in one count), and
 * the same close. Its state is guarded by the service's monitor. Closing the service refuses every
 * later request and memory operation here and cuts short the requests still out, at their
 * reserved worst case; nothing else cuts one short. A request is charged to its actor and the server, and to the player it is
 * made for when there is one.
 *
 * <p>A request starts and what a body senses is read only on the Paper server thread. Memory
 * futures complete on the memory storage worker ({@link DurableActorMemory}); after close they
 * fail at once, on the caller's thread.
 */
public final class DetachedMind implements ObservedMemoryPort, VillageTalk.Mind {
    private final ActorMindService owner;
    private final ActorContextReader contexts;
    private final DurableActorMemory memory;
    private final LanguageModel model;
    private final BooleanSupplier serverThread;
    private final InferenceBudget budget;
    /** Provider futures of requests still out. Guarded by the owner's monitor. */
    private final Set<CompletableFuture<LanguageModelResult>> sent = new HashSet<>();
    private Consumer<UUID> meetingChanges = ignored -> { };

    /** Made only by {@code owner}, from the collaborators it owns; performs no call. */
    DetachedMind(ActorMindService owner, ActorContextReader contexts, DurableActorMemory memory, LanguageModel model,
                 BooleanSupplier serverThread, InferenceBudget budget) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.model = Objects.requireNonNull(model, "model");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.budget = Objects.requireNonNull(budget, "budget");
    }

    /**
     * Submits one request for an actor outside any conversation. No binding is taken or checked,
     * so a talk that opens or ends meanwhile neither waits for this request nor drops it, and the
     * caller decides whether the answer still applies when it arrives. The request is charged to
     * its actor and the server, counts toward the service's {@code maxPendingRequests}, and is cut
     * short only by the service's close. Dialogue is never detached. Server thread only.
     *
     * @return the provider's result, or an unavailable one naming the spend cap, the missing
     *     capacity or the failure; never a failed future
     */
    @Override
    public CompletableFuture<LanguageModelResult> generateDetached(LanguageModelRequest request) {
        return generateDetached(request, Optional.empty());
    }

    /**
     * As {@link #generateDetached(LanguageModelRequest)}, also charged to the player it is made for,
     * such as the one whose conversation is being remembered.
     */
    public CompletableFuture<LanguageModelResult> generateDetached(
            LanguageModelRequest request, Optional<UUID> onBehalfOf) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(onBehalfOf, "onBehalfOf");
        if (request.intent() == LanguageModelRequest.Intent.DIALOGUE) {
            throw new IllegalArgumentException("Dialogue is generated for a bound conversation.");
        }
        if (!serverThread.getAsBoolean()) {
            return unavailable(request, "Generation initiation requires the Paper server thread.");
        }
        InferenceBudget.Admission spend = budget.admit(onBehalfOf, request.actorId(), request);
        if (!spend.granted()) {
            return unavailable(request, spend.refusal().orElseThrow());
        }
        CompletableFuture<LanguageModelResult> backend;
        synchronized (owner) {
            String refusal = owner.closed() ? "Actor mind service is closed."
                    : owner.atCapacity() ? "Generation capacity is exhausted." : null;
            if (refusal == null) {
                try {
                    backend = Objects.requireNonNull(model.generate(request), "model future");
                } catch (RuntimeException failure) {
                    backend = null;
                    refusal = "Language-model generation failed.";
                }
            } else {
                backend = null;
            }
            if (backend == null) {
                spend.release();
                return unavailable(request, refusal);
            }
            sent.add(backend);
        }
        CompletableFuture<LanguageModelResult> provider = backend;
        CompletableFuture<LanguageModelResult> result = new CompletableFuture<>();
        provider.whenComplete((answer, failure) -> {
            spend.settle(failure == null ? answer : null);
            synchronized (owner) {
                sent.remove(provider);
            }
            result.complete(failure == null && answer != null && answer.matches(request) ? answer
                    : LanguageModelResult.unavailable(request, "Language-model generation failed."));
        });
        return result;
    }

    /**
     * The spend cap that would refuse a request for this actor made for no player now, as a
     * {@code spend_<scope>_<rate|day|month>} code, or empty when one would be admitted. Safe from
     * any thread.
     */
    @Override
    public Optional<String> spendRefusal(UUID actorId) {
        return budget.refusal(Optional.empty(), Objects.requireNonNull(actorId, "actorId"));
    }

    /**
     * What a resident's body senses now, as the block {@link ObservedBodyContext} builds for a
     * dialogue turn. Server thread only: empty off it and when Core cannot give this actor's
     * context. A section Core could not read is marked unknown inside the block, as it is in a
     * dialogue turn.
     */
    @Override
    public Optional<JsonObject> observedNow(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (!serverThread.getAsBoolean()) {
            return Optional.empty();
        }
        return owner.readCore(actorId).value()
                .map(core -> ObservedBodyContext.of(core, contexts.surroundings(core.actor().actorId())));
    }

    /** Event ingestion's write: the caller attributed the character. */
    @Override
    public CompletableFuture<MemoryWriteResult> rememberObserved(
            UUID actorId, UUID characterId, ActorMemorySource source, String summary, Optional<UUID> aboutPlayer,
            Optional<String> topic) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable()
                    : memory.rememberObserved(actorId, characterId, source, summary, aboutPlayer, topic);
        }
    }

    /**
     * Admits one memory of a conversation that has ended. The caller attributed the character
     * when the conversation was open; its binding is gone by now.
     */
    @Override
    public CompletableFuture<MemoryWriteResult> rememberConversation(
            UUID actorId, UUID characterId, ActorMemorySource source, String summary, UUID counterpart, String topic,
            boolean confidential, java.util.Optional<java.util.Set<UUID>> foldedSources) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable()
                    : memory.rememberConversation(actorId, characterId, source, summary, counterpart, topic,
                    confidential, foldedSources);
        }
    }

    /** Bounded positive NAME/meeting IDs, never an absence certificate; SQL failures remain failed futures. */
    public CompletableFuture<Optional<Set<UUID>>> knownPlayerEvidence(UUID characterId) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.knownPlayerEvidence(characterId);
        }
    }

    /** An admitted player's line may already be heard before its asynchronous reply exists. */
    public void beginMeeting(UUID character, UUID publication) {
        memory.beginMeeting(character, publication);
        meetingChanged(character);
    }

    /** Published UUID-only meeting evidence; no model or conversation summary. */
    public CompletableFuture<MemoryWriteResult> rememberMeeting(PlayerMeeting meeting) {
        synchronized (owner) {
            if (owner.closed()) {
                return ActorMindService.memoryUnavailable();
            }
            meetingChanged(meeting.characterId()); // Withdraw old absence before enqueueing this contact.
            var saved = memory.rememberMeeting(meeting);
            saved.whenComplete((ignored, failure) -> meetingChanged(meeting.characterId()));
            return saved;
        }
    }

    /** Marks incomplete coverage without recording any player or text (for unanswered first words). */
    public void incompleteMeetings(UUID characterId) {
        memory.incompleteMeetings(characterId);
        meetingChanged(characterId);
    }

    /** Installs the server-dispatched whole-relation invalidation owned by the dialogue installation. */
    public void onMeetingChanges(Consumer<UUID> changed) {
        synchronized (owner) {
            meetingChanges = Objects.requireNonNull(changed, "changed");
        }
    }

    private void meetingChanged(UUID character) {
        synchronized (owner) {
            if (!owner.closed()) {
                try {
                    meetingChanges.accept(character);
                } catch (RuntimeException failure) {
                    memory.incompleteMeetings(character);
                }
            }
        }
    }

    /** The owner must additionally cover its own autonomous player contacts. */
    public CompletableFuture<Optional<Set<UUID>>> knownPlayers(UUID characterId, java.time.Instant createdAt) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.knownPlayers(characterId, createdAt);
        }
    }

    @Override
    public CompletableFuture<MemoryWriteResult> rememberDeal(PlayerDealRecord deal) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.rememberDeal(deal);
        }
    }

    @Override
    public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.loadCursor(consumerId);
        }
    }

    @Override
    public CompletableFuture<Void> saveCursorWithGaps(String consumerId, IngestionCursor cursor,
            Set<Gap> gaps) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.saveCursorWithGaps(consumerId, cursor, gaps);
        }
    }

    @Override
    public CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable() : memory.saveCursor(consumerId, cursor);
        }
    }

    /**
     * Reads what a character brings to a talk with the ones in {@code with}, such as a talk
     * between two residents: the newest of its durable history and what it keeps of them.
     */
    @Override
    public CompletableFuture<List<ActorMemoryEntry>> recallCharacter(UUID characterId, int limit, Set<UUID> with) {
        synchronized (owner) {
            return owner.closed() ? ActorMindService.memoryUnavailable()
                    : memory.recallCharacter(characterId, limit, with);
        }
    }

    /** How many requests are still out, for the service's one total. Caller holds the owner's monitor. */
    int outstanding() {
        return sent.size();
    }

    /**
     * Hands over every request still out for the service's close to cut short, and forgets them.
     * Caller holds the owner's monitor and cancels them after releasing it.
     */
    List<CompletableFuture<LanguageModelResult>> takeForClose() {
        List<CompletableFuture<LanguageModelResult>> taken = List.copyOf(sent);
        sent.clear();
        return taken;
    }

    private static CompletableFuture<LanguageModelResult> unavailable(LanguageModelRequest request, String reason) {
        return CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, reason));
    }
}
