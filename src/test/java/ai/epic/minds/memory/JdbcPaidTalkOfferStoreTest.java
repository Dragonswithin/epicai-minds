package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real offline SQL fault/restart controls; neither H2 nor these metadata rows certify native payment. */
final class JdbcPaidTalkOfferStoreTest {
    private final Instant now = Instant.parse("2026-11-17T20:00:00Z");
    private final UUID character = UUID.randomUUID(), buyer = UUID.randomUUID(), about = UUID.randomUUID();
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository memories;
    private JdbcPaidTalkOfferStore store;
    private PaidTalkOfferStore.Offer offer;

    @BeforeEach void schema() throws SQLException {
        data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        memories = new JdbcCharacterMemoryRepository(data, () -> { }); memories.initializeSchema();
        store = new JdbcPaidTalkOfferStore(data);
        offer = new PaidTalkOfferStore.Offer(UUID.randomUUID(), UUID.randomUUID(), character, UUID.randomUUID(),
                buyer, about, "Rowan", 2, now, now.plusSeconds(30));
    }

    @Test void fullPrivateContextSurvivesReopenAndExpiryNeverPretendsNoPaymentOccurred() throws Exception {
        assertEquals(PaidTalkOfferStore.Prepared.STORED, store.prepare(offer));
        assertEquals(offer, new JdbcPaidTalkOfferStore(data).get(offer.offerId()).orElseThrow().offer());
        assertTrue(store.unresolved(character, buyer, about));
        assertEquals(1, store.pending(8, 0).size());
        assertTrue(store.get(offer.offerId()).isPresent(), "Owner expiry is not a no-transfer observation");
        assertTrue(store.unresolved(character, buyer, about));
    }

    @Test void idRebindingAndAnotherPendingPurchaseOfTheSameInformationAreRefused() throws Exception {
        store.prepare(offer);
        assertEquals(PaidTalkOfferStore.Prepared.DUPLICATE, store.prepare(offer));
        var changed = copy(offer.offerId(), character, buyer, about, 3);
        assertEquals(PaidTalkOfferStore.Prepared.CONFLICT, store.prepare(changed));
        assertEquals(PaidTalkOfferStore.Prepared.BLOCKED, store.prepare(copy(UUID.randomUUID(), character, buyer, about, 2)));
        assertEquals(PaidTalkOfferStore.Prepared.STORED, store.prepare(copy(UUID.randomUUID(), UUID.randomUUID(), buyer, about, 2)));
        assertEquals(PaidTalkOfferStore.Prepared.STORED, store.prepare(copy(UUID.randomUUID(), character, UUID.randomUUID(), about, 2)));
        assertEquals(3, store.pending(8, 0).size());
    }

    @Test void acknowledgedBeginIsOneUseAndRestartNeverRestoresPermissionToSubmit() throws Exception {
        store.prepare(offer);
        assertTrue(store.begin(offer)); assertFalse(store.begin(offer));
        store = new JdbcPaidTalkOfferStore(data);
        assertEquals(PaidTalkOfferStore.Phase.SUBMITTING, store.get(offer.offerId()).orElseThrow().phase());
        assertFalse(store.begin(offer));
        assertEquals(PaidTalkOfferStore.Prepared.BLOCKED, store.prepare(copy(UUID.randomUUID(), character, buyer, about, 2)));
    }

    @Test void actualOriginalRequestAndFirstCompletionTimeStayStableThroughReplayAndReceiptAcknowledgement() throws Exception {
        UUID request = admitted();
        var first = store.completed(offer, request, now.plusSeconds(4));
        assertEquals(first, store.completed(offer, request, now.plusSeconds(10)));
        var reopened = new JdbcPaidTalkOfferStore(data);
        assertEquals(first, reopened.get(offer.offerId()).orElseThrow());
        assertTrue(reopened.unresolved(character, buyer, about), "Completed payment still needs its memory receipt");
        ActorMemoryEntry receipt = receipt(first);
        assertEquals(MemoryWriteResult.ACCEPTED, memories.remember(receipt, 16));
        reopened.acknowledge(offer, request, first.completedAt().orElseThrow());
        reopened.acknowledge(offer, request, first.completedAt().orElseThrow());
        assertFalse(reopened.unresolved(character, buyer, about));
        assertTrue(reopened.pending(8, 0).isEmpty()); assertFalse(reopened.begin(offer));
        assertEquals(PaidTalkOfferStore.Phase.ACKNOWLEDGED, reopened.get(offer.offerId()).orElseThrow().phase());
    }

    @Test void failedMemoryWriteKeepsThePurchaseBlockedAndSameSourceCanRecoverAsAcceptedThenDuplicate() throws Exception {
        UUID request = admitted();
        var paid = store.completed(offer, request, now.plusSeconds(3));
        sql("ALTER TABLE epicai_minds_character_memories ADD CONSTRAINT deny_receipt CHECK(topic<>'paid_talk')");
        assertThrows(SQLException.class, () -> memories.remember(receipt(paid), 16));
        assertTrue(store.unresolved(character, buyer, about));
        assertEquals(PaidTalkOfferStore.Phase.RECEIPT_DUE, new JdbcPaidTalkOfferStore(data).get(offer.offerId()).orElseThrow().phase());
        sql("ALTER TABLE epicai_minds_character_memories DROP CONSTRAINT deny_receipt");
        assertEquals(MemoryWriteResult.ACCEPTED, memories.remember(receipt(paid), 16));
        assertEquals(MemoryWriteResult.DUPLICATE, memories.remember(receipt(paid), 16));
        store.acknowledge(offer, request, paid.completedAt().orElseThrow());
        assertFalse(store.unresolved(character, buyer, about));
    }

    @Test void callerCannotAcknowledgeAMissingOrConflictingDurableReceipt() throws Exception {
        UUID request = admitted(); var paid = store.completed(offer, request, now.plusSeconds(3));
        assertThrows(SQLException.class, () -> store.acknowledge(offer, request, paid.completedAt().orElseThrow()),
                "A successful caller callback is not itself the durable receipt");
        ActorMemoryEntry exact = receipt(paid);
        var conflict = new ActorMemoryEntry(exact.actorId(), exact.memoryIdentity(), exact.source(), "Different given name",
                exact.committedAt(), exact.counterpart(), exact.topic(), exact.confidential(), exact.foldedSources());
        assertEquals(MemoryWriteResult.ACCEPTED, memories.remember(conflict, 16));
        assertThrows(SQLException.class, () -> store.acknowledge(offer, request, paid.completedAt().orElseThrow()));
        assertTrue(store.unresolved(character, buyer, about));
    }

    @Test void anOwnerUnknownReplyBlocksResaleUntilSameIdGivesAnActualRequestOrDefiniteNoTransfer() throws Exception {
        store.prepare(offer); store.begin(offer); store.review(offer);
        assertTrue(store.unresolved(character, buyer, about)); assertFalse(store.begin(offer));
        UUID request = UUID.randomUUID(); store.bindRequest(offer, request);
        assertEquals(PaidTalkOfferStore.Phase.REQUESTED, store.get(offer.offerId()).orElseThrow().phase());
        assertThrows(SQLException.class, () -> store.noTransfer(offer), "Known request cannot be erased by assuming no payment");
        assertThrows(SQLException.class, () -> store.bindRequest(offer, UUID.randomUUID()));
        assertTrue(store.unresolved(character, buyer, about));
    }

    @Test void onlyActualOwnerNoTransferClosesAnUnadmittedOfferAndNeverCreatesAReceipt() throws Exception {
        store.prepare(offer); store.begin(offer); store.review(offer); store.noTransfer(offer);
        assertFalse(store.unresolved(character, buyer, about)); assertFalse(store.begin(offer));
        assertTrue(store.get(offer.offerId()).orElseThrow().completedAt().isEmpty());
        assertThrows(SQLException.class, () -> store.completed(offer, UUID.randomUUID(), now.plusSeconds(5)));
        assertEquals(PaidTalkOfferStore.Prepared.STORED, store.prepare(copy(UUID.randomUUID(), character, buyer, about, 2)));
    }

    @Test void sourceConflictReviewAndForgedIdentityOrReceiptCannotReleaseThePendingSubject() throws Exception {
        UUID request = admitted(); var paid = store.completed(offer, request, now.plusSeconds(2));
        assertThrows(SQLException.class, () -> store.acknowledge(offer, UUID.randomUUID(), paid.completedAt().orElseThrow()));
        assertThrows(SQLException.class, () -> store.acknowledge(offer, request, now.plusSeconds(3)));
        var different = copy(offer.offerId(), UUID.randomUUID(), buyer, about, 2);
        assertThrows(SQLException.class, () -> store.acknowledge(different, request, paid.completedAt().orElseThrow()));
        store.review(offer);
        assertEquals(PaidTalkOfferStore.Phase.REVIEW, store.completed(offer, request, now.plusSeconds(8)).phase());
        assertThrows(SQLException.class, () -> store.acknowledge(offer, request, paid.completedAt().orElseThrow()));
        assertTrue(store.unresolved(character, buyer, about));
    }

    @Test void sqlFailureRollsBackThePhaseAndLostCommitAcknowledgementCannotResubmitOrChangeReceiptTime() throws Exception {
        store.prepare(offer);
        sql("ALTER TABLE epicai_minds_paid_talk_offers ADD CONSTRAINT deny_begin CHECK(phase<>'SUBMITTING')");
        assertThrows(SQLException.class, () -> store.begin(offer));
        assertEquals(PaidTalkOfferStore.Phase.PREPARED, store.get(offer.offerId()).orElseThrow().phase());
        sql("ALTER TABLE epicai_minds_paid_talk_offers DROP CONSTRAINT deny_begin");
        var lost = new JdbcPaidTalkOfferStore(lostCommitAcknowledgement());
        assertThrows(SQLException.class, () -> lost.begin(offer)); // Row committed; caller must not dispatch on this failure.
        assertFalse(store.begin(offer));
        UUID request = UUID.randomUUID(); store.bindRequest(offer, request);
        var lostCompletion = new JdbcPaidTalkOfferStore(lostCommitAcknowledgement());
        assertThrows(SQLException.class, () -> lostCompletion.completed(offer, request, now.plusSeconds(5)));
        var retained = store.completed(offer, request, now.plusSeconds(20));
        assertEquals(now.plusSeconds(5), retained.completedAt().orElseThrow());
        assertTrue(store.unresolved(character, buyer, about));
    }

    @Test void lostAcknowledgementAfterMemoryReceiptAndJournalCommitReopensAsAcknowledgedWithoutAnotherMemory() throws Exception {
        UUID request = admitted(); var paid = store.completed(offer, request, now.plusSeconds(3));
        assertEquals(MemoryWriteResult.ACCEPTED, memories.remember(receipt(paid), 16));
        var lost = new JdbcPaidTalkOfferStore(lostCommitAcknowledgement());
        assertThrows(SQLException.class, () -> lost.acknowledge(offer, request, paid.completedAt().orElseThrow()));
        assertEquals(PaidTalkOfferStore.Phase.ACKNOWLEDGED, store.get(offer.offerId()).orElseThrow().phase());
        assertFalse(store.unresolved(character, buyer, about));
        assertEquals(MemoryWriteResult.DUPLICATE, memories.remember(receipt(paid), 16));
    }

    @Test void concurrentBeginAdmitsOnceAndCompetingFirstOffersCannotCreateTwoPendingPurchases() throws Exception {
        store.prepare(offer);
        var start = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> beginAfter(start));
        var second = CompletableFuture.supplyAsync(() -> beginAfter(start));
        start.countDown(); assertEquals(1, (first.join() ? 1 : 0) + (second.join() ? 1 : 0));
        UUID another = UUID.randomUUID(); var a = copy(UUID.randomUUID(), character, buyer, another, 2);
        var b = copy(UUID.randomUUID(), character, buyer, another, 2);
        var together = new CountDownLatch(1);
        var one = CompletableFuture.supplyAsync(() -> prepareAfter(together, a));
        var two = CompletableFuture.supplyAsync(() -> prepareAfter(together, b));
        together.countDown(); assertEquals(1, (one.join() ? 1 : 0) + (two.join() ? 1 : 0));
        assertEquals(2, store.pending(8, 0).size());
    }

    @Test void pruningDoesNotLoseUnresolvedContextAndReadFailuresAreNotAnEmptySafeAnswer() throws Exception {
        store.prepare(offer);
        for (int i = 0; i < 3; i++) {
            memories.remember(new ActorMemoryEntry(offer.actorId(), character,
                    new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, now),
                    "A traveller talked.", now, Optional.of(buyer), Optional.of("personal"), false, Optional.empty()), 1);
        }
        assertTrue(store.unresolved(character, buyer, about));
        assertThrows(IllegalArgumentException.class, () -> store.pending(257, 0));
        sql("ALTER TABLE epicai_minds_paid_talk_offers RENAME TO fixture_unavailable");
        assertThrows(SQLException.class, () -> store.unresolved(character, buyer, about));
        assertThrows(SQLException.class, () -> store.pending(8, 0));
    }

    @Test void acknowledgedKnowledgeCannotBeSoldAgainEvenIfItsProseReceiptIsPruned() throws Exception {
        UUID request = admitted(); var paid = store.completed(offer,request,now.plusSeconds(2));
        memories.remember(receipt(paid),16); store.acknowledge(offer,request,paid.completedAt().orElseThrow());
        sql("DELETE FROM epicai_minds_character_memories WHERE topic='paid_talk'");
        assertEquals(PaidTalkOfferStore.Prepared.BLOCKED,store.prepare(copy(UUID.randomUUID(),character,buyer,about,2)),
                "Receipt retention is never permission to charge again for already acknowledged knowledge");
        var news = new PaidTalkOfferStore.Offer(UUID.randomUUID(),offer.actorId(),character,offer.bodyId(),buyer,about,
                offer.givenName(),2,now.plusSeconds(3),now.plusSeconds(60));
        assertEquals(PaidTalkOfferStore.Prepared.STORED,store.prepare(news),"Genuinely newer knowledge may still be sold");
    }

    private UUID admitted() throws SQLException {
        store.prepare(offer); assertTrue(store.begin(offer));
        UUID request = UUID.randomUUID(); store.bindRequest(offer, request); return request;
    }
    private PaidTalkOfferStore.Offer copy(UUID id, UUID identity, UUID player, UUID subject, int price) {
        return new PaidTalkOfferStore.Offer(id, offer.actorId(), identity, offer.bodyId(), player, subject,
                "Rowan", price, now, now.plusSeconds(30));
    }
    private ActorMemoryEntry receipt(PaidTalkOfferStore.Pending paid) {
        Instant at = paid.offer().offeredAt();
        return new ActorMemoryEntry(offer.actorId(), character, PaidTalkReceipt.source(character, buyer, about, at),
                offer.givenName(), at, Optional.of(buyer), Optional.of(PaidTalkReceipt.TOPIC), false, Optional.empty());
    }
    private boolean beginAfter(CountDownLatch start) {
        try { start.await(); return new JdbcPaidTalkOfferStore(data).begin(offer); }
        catch (Exception failed) { throw new RuntimeException(failed); }
    }
    private boolean prepareAfter(CountDownLatch start, PaidTalkOfferStore.Offer value) {
        try { start.await(); return new JdbcPaidTalkOfferStore(data).prepare(value) == PaidTalkOfferStore.Prepared.STORED; }
        catch (SQLException refused) { return false; } // A raced unique insert grants no acknowledgement.
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
    }
    private void sql(String text) throws SQLException {
        try (var connection = data.getConnection(); var statement = connection.createStatement()) { statement.execute(text); }
    }
    private DataSource lostCommitAcknowledgement() {
        AtomicBoolean fail = new AtomicBoolean(true);
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
            Object value;
            try { value = method.invoke(data, args); } catch (InvocationTargetException failure) { throw failure.getCause(); }
            if (!method.getName().equals("getConnection")) { return value; }
            Connection real = (Connection) value;
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (ignored, operation, parameters) -> {
                Object result;
                try { result = operation.invoke(real, parameters); } catch (InvocationTargetException failure) { throw failure.getCause(); }
                if (operation.getName().equals("commit") && fail.compareAndSet(true, false)) { throw new SQLException("fixture commit acknowledgement lost"); }
                return result;
            });
        });
    }
}
