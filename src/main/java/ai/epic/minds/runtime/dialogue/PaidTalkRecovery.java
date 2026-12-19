package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkOfferStore;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Asynchronous private receipt recovery. It reads the original owner approval, and never decides or reissues it. */
public final class PaidTalkRecovery implements AutoCloseable {
    @FunctionalInterface public interface Worker { CompletableFuture<?> execute(Runnable work); }
    @FunctionalInterface public interface SaleReporter { boolean report(UUID buyer, PaidTalk.Sale sale, java.time.Instant at); }
    private static final int PAGE = 16;
    private final PaidTalkOfferStore store;
    private final Worker worker;
    private final ConversationMemoryWriter memories;
    private final SaleReporter sales;
    private final Supplier<Optional<ResidentActionPort>> provider;
    private final Consumer<Runnable> dispatch;
    private final BooleanSupplier serverThread;
    private final Clock clock;
    private final Consumer<String> log;
    private volatile boolean closed;
    private boolean polling;
    private int offset;

    public PaidTalkRecovery(PaidTalkOfferStore store, Worker worker, ConversationMemoryWriter memories, SaleReporter sales,
            Supplier<Optional<ResidentActionPort>> provider, Consumer<Runnable> dispatch, BooleanSupplier serverThread,
            Clock clock, Consumer<String> log) {
        this.store = Objects.requireNonNull(store); this.worker = Objects.requireNonNull(worker);
        this.memories = Objects.requireNonNull(memories); this.provider = Objects.requireNonNull(provider);
        this.sales = Objects.requireNonNull(sales);
        this.dispatch = Objects.requireNonNull(dispatch); this.serverThread = Objects.requireNonNull(serverThread);
        this.clock = Objects.requireNonNull(clock); this.log = Objects.requireNonNull(log);
    }

    /** SQL uncertainty suppresses new paid offers only; ordinary conversation remains possible. */
    public CompletableFuture<Boolean> ready(DialogueTarget target) {
        return database(() -> !store.unresolved(target.characterId(), target.playerId()))
                .handle((ready, failure) -> failure == null && Boolean.TRUE.equals(ready));
    }

    /** Must acknowledge this metadata before showing the original owner's approval button. */
    public CompletableFuture<Optional<PaidTalkOfferStore.Offer>> prepare(ResidentActionPort.ApprovalOffer owner,
            DialogueTarget target, PaidTalk.Offer information) {
        if (!owner.ask().actorId().equals(target.actorId()) || !owner.ask().characterId().equals(target.characterId())
                || !owner.ask().playerId().equals(target.playerId())) { return CompletableFuture.completedFuture(Optional.empty()); }
        return database(() -> {
            var offeredAt = information.knownThrough();
            var correlation = new PaidTalkOfferStore.Offer(owner.id(), target.actorId(), target.characterId(),
                    target.entityId(), target.playerId(), information.about(), information.name(), information.emeralds(),
                    offeredAt, owner.expiresAt());
            if (owner.ask().kind() != ResidentActionPort.Kind.TAKE || !owner.ask().residentGives().isEmpty()
                    || !owner.ask().playerGives().equals(List.of(new ResidentActionPort.Stack(PaidTalk.COIN, information.emeralds())))) {
                return Optional.empty();
            }
            var result = store.prepare(correlation);
            if (result != PaidTalkOfferStore.Prepared.STORED && result != PaidTalkOfferStore.Prepared.DUPLICATE) { return Optional.empty(); }
            return store.get(owner.id()).filter(row -> row.phase() == PaidTalkOfferStore.Phase.PREPARED)
                    .map(PaidTalkOfferStore.Pending::offer);
        });
    }

    public CompletableFuture<Boolean> begin(PaidTalkOfferStore.Offer exact) { return database(() -> store.begin(exact)); }

    /** Explicit owner REVIEW dominates all last-known progress. A missing response never proves no transfer. */
    public CompletableFuture<Boolean> observe(PaidTalkOfferStore.Offer exact, ResidentActionPort.Approval approval) {
        if (!exact.offerId().equals(approval.offerId())) { return CompletableFuture.completedFuture(false); }
        var recorded = database(() -> {
            switch (approval.state()) {
                case REVIEW_REQUIRED -> store.review(exact);
                case DECLINED, EXPIRED, REFUSED -> {
                    if (approval.requestId().isEmpty()) { store.noTransfer(exact); } else { store.review(exact); }
                }
                case SUBMITTED -> {
                    if (approval.requestId().isEmpty()) { store.review(exact); break; }
                    UUID request = approval.requestId().orElseThrow();
                    store.bindRequest(exact, request);
                    if (approval.paymentCompleted()) { return Optional.of(store.completed(exact, request, clock.instant())); }
                    if (approval.progress().filter(ResidentActionPort.Progress::ended).isPresent()) { store.review(exact); }
                }
                case OFFERED -> { } // An unused offer is neither payment nor permission to retry a decision.
            }
            return Optional.<PaidTalkOfferStore.Pending>empty();
        });
        return recorded.thenCompose(paid -> paid.isEmpty() ? CompletableFuture.completedFuture(false) : receipt(paid.orElseThrow()));
    }

    private CompletableFuture<Boolean> receipt(PaidTalkOfferStore.Pending paid) {
        if (paid.phase() == PaidTalkOfferStore.Phase.ACKNOWLEDGED) { return CompletableFuture.completedFuture(true); }
        if (paid.phase() != PaidTalkOfferStore.Phase.RECEIPT_DUE) { return CompletableFuture.completedFuture(false); }
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        onMain(() -> {
            var offer = paid.offer();
            var information = new PaidTalk.Offer(offer.aboutId(), offer.givenName(), 1, offer.emeralds(), offer.offeredAt());
            // The immutable offer bounds the knowledge sold; delayed observation/recovery must not buy later facts.
            memories.sold(offer.actorId(), offer.characterId(), offer.buyerId(), information, offer.offeredAt())
                    .whenComplete((ignored, failure) -> {
                        if (failure != null) { result.complete(false); return; } // Keep RECEIPT_DUE; stable source replay may prove DUPLICATE.
                        onMain(() -> {
                            if (!sales.report(offer.buyerId(), new PaidTalk.Sale(paid.requestId().orElseThrow(), information),
                                    paid.completedAt().orElseThrow())) { result.complete(false); return; }
                            database(() -> {
                                store.acknowledge(offer, paid.requestId().orElseThrow(), paid.completedAt().orElseThrow());
                                return true;
                            }).whenComplete((acknowledged, error) -> result.complete(error == null && Boolean.TRUE.equals(acknowledged)));
                        }, () -> result.complete(false));
                    });
        }, () -> result.complete(false));
        return result;
    }

    /** One bounded fair recovery page; the only owner call is approval(original id), never decide or submit. */
    public void sweep() {
        if (closed || !serverThread.getAsBoolean() || polling) { return; }
        polling = true;
        database(() -> store.pending(PAGE, offset)).whenComplete((rows, failure) -> onMain(() -> {
            if (failure != null) { polling = false; report("storage_unavailable"); return; }
            offset = rows.size() == PAGE && offset < Integer.MAX_VALUE - PAGE ? offset + PAGE : 0;
            List<CompletableFuture<Boolean>> updates = new ArrayList<>();
            Optional<ResidentActionPort> owner;
            try { owner = provider.get(); } catch (RuntimeException | LinkageError unavailable) { owner = Optional.empty(); }
            if (owner.isPresent()) {
                for (var row : rows) {
                    try {
                        var approval = owner.orElseThrow().approval(ownerOffer(row.offer()));
                        approval.ifPresent(value -> updates.add(observe(row.offer(), value)));
                    } catch (RuntimeException | LinkageError unavailable) { /* Preserve unresolved facts. */ }
                }
            }
            CompletableFuture.allOf(updates.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) ->
                    onMain(() -> polling = false, () -> { }));
        }, () -> { }));
    }

    private ResidentActionPort.ApprovalOffer ownerOffer(PaidTalkOfferStore.Offer offer) {
        var ask = new ResidentActionPort.Ask(offer.actorId(), offer.characterId(), offer.buyerId(), ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack(PaidTalk.COIN, offer.emeralds())));
        return new ResidentActionPort.ApprovalOffer(offer.offerId(), ask, offer.expiresAt());
    }

    private <T> CompletableFuture<T> database(Callable<T> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (closed) { return CompletableFuture.failedFuture(new IllegalStateException("Paid receipt recovery is closed.")); }
        try {
            worker.execute(() -> {
                try { result.complete(operation.call()); } catch (Exception failure) { result.completeExceptionally(failure); }
            }).whenComplete((ignored, failure) -> { if (failure != null) { result.completeExceptionally(failure); } });
        } catch (RuntimeException refused) { result.completeExceptionally(refused); }
        return result;
    }

    private void onMain(Runnable task, Runnable refused) {
        if (closed) { refused.run(); return; }
        try {
            dispatch.accept(() -> {
                if (closed || !serverThread.getAsBoolean()) { refused.run(); return; }
                try { task.run(); } catch (RuntimeException | LinkageError failure) { refused.run(); report("recovery_unavailable"); }
            });
        } catch (RuntimeException failure) { refused.run(); }
    }

    private void report(String code) { try { log.accept("Paid information recovery: outcome=unresolved code=" + code); } catch (RuntimeException ignored) { } }
    @Override public void close() { closed = true; }
}
