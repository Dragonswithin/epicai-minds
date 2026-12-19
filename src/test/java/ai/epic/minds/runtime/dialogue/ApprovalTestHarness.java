package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;
import org.h2.jdbcx.JdbcDataSource;

/** Offline real SQL receipts plus a controlled display; the native transport is tested separately. */
final class ApprovalTestHarness implements PlayerApprovalDisplay, AutoCloseable {
    final JdbcDataSource data = new JdbcDataSource();
    final JdbcCharacterMemoryRepository memories;
    final JdbcPaidTalkOfferStore store;
    final PaidTalkRecovery recovery;
    final ConversationApprovals approvals;
    final List<PaidTalk.Offer> sold = new ArrayList<>();
    final List<UUID> soldBy = new ArrayList<>();
    final Map<UUID, Shown> shown = new HashMap<>();
    Instant now = Instant.parse("2026-11-09T12:00:00Z");
    final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    };
    boolean report = true;
    private ConversationMemoryWriter writer;
    private PaidTalkRecovery.SaleReporter reporter;
    private Supplier<Optional<ResidentActionPort>> owner;
    private Consumer<Runnable> dispatch;
    ApprovalTestHarness(Supplier<Optional<ResidentActionPort>> owner, Function<DialogueTarget, BooleanSupplier> scope,
            Consumer<Runnable> dispatch, BiConsumer<UUID, String> notices) {
        this(owner, scope, dispatch, notices, work -> { work.run(); return CompletableFuture.completedFuture(null); });
    }
    ApprovalTestHarness(Supplier<Optional<ResidentActionPort>> owner, Function<DialogueTarget, BooleanSupplier> scope,
            Consumer<Runnable> dispatch, BiConsumer<UUID, String> notices, PaidTalkRecovery.Worker worker) {
        try {
            data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            memories = new JdbcCharacterMemoryRepository(data, () -> { }); memories.initializeSchema();
            store = new JdbcPaidTalkOfferStore(data);
        } catch (Exception failure) { throw new AssertionError(failure); }
        this.owner=owner; this.dispatch=dispatch;
        writer = new ConversationMemoryWriter((request, player) -> { throw new AssertionError("No provider"); },
                (actor, character, source, summary, counterpart, topic, confidential, folded) -> {
                    try {
                        return CompletableFuture.completedFuture(memories.remember(new ActorMemoryEntry(actor, character,
                                source, summary, source.occurredAt(), Optional.of(counterpart), Optional.of(topic), confidential, folded), 128));
                    } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
                }, ignored -> { });
        reporter = (buyer, sale, at) -> {
            if (!report) { return false; }
            if (!soldBy.contains(sale.requestId())) { soldBy.add(sale.requestId()); sold.add(sale.offer()); }
            return true;
        };
        recovery = new PaidTalkRecovery(store, worker, writer, reporter, owner, dispatch, () -> true, clock, ignored -> { });
        approvals = new ConversationApprovals(owner, this, recovery, scope, dispatch, notices, clock);
    }
    PaidTalkRecovery reopenedRecovery() {
        recovery.close();
        return new PaidTalkRecovery(new JdbcPaidTalkOfferStore(data), work -> {
            work.run(); return CompletableFuture.completedFuture(null);
        }, writer, reporter, owner, dispatch, () -> true, clock, ignored -> { });
    }
    public boolean show(AgreementButtons.Offer offer, Predicate<AgreementButtons.Offer> current,
            Consumer<AgreementButtons.Decision> answer) {
        shown.put(offer.target().playerId(), new Shown(offer, current, answer)); return true;
    }
    public void revoke(UUID player) { shown.remove(player); }
    boolean click(DialogueTarget target, boolean agree) {
        var next = shown.get(target.playerId());
        if (next == null || !clock.instant().isBefore(next.offer.expiresAt()) || !next.current.test(next.offer)) { return false; }
        shown.remove(target.playerId()); next.answer.accept(new AgreementButtons.Decision(next.offer, agree)); return true;
    }
    List<ActorMemoryEntry> recalled(DialogueTarget target) {
        try { return memories.recall(target.characterId(), 128, Set.of(target.playerId())); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }
    public void close() { approvals.close(); recovery.close(); }
    record Shown(AgreementButtons.Offer offer, Predicate<AgreementButtons.Offer> current,
                         Consumer<AgreementButtons.Decision> answer) { }
}
