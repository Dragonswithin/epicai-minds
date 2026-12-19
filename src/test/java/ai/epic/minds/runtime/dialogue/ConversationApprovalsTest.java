package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.minds.memory.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** Actual SQL/callback composition controls, without Paper, provider, consent minting or native transfers. */
final class ConversationApprovalsTest {
    private final DialogueTarget target = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "TestPlayer", "Rowan");
    private final PaidTalk.Offer information = new PaidTalk.Offer(UUID.randomUUID(), "Morgan", 1, 2, java.time.Instant.parse("2026-11-09T12:00:00Z"));
    private final RequestOwnerFixture owner = new RequestOwnerFixture();
    private final AtomicBoolean current = new AtomicBoolean(true);
    private final ApprovalTestHarness fixture = new ApprovalTestHarness(() -> Optional.of(owner),
            ignored -> current::get, Runnable::run, (player, text) -> { });

    private ResidentActionPort.Ask ask() {
        return new ResidentActionPort.Ask(target.actorId(), target.characterId(), target.playerId(), ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack(PaidTalk.COIN, 2)));
    }
    private void offer() { fixture.approvals.prepare(target, ask(), Optional.of(information)); }
    private void sql(String command) throws Exception {
        try (var connection = fixture.data.getConnection(); var statement = connection.createStatement()) { statement.execute(command); }
    }

    @Test void anAgreedOfferTheOwnerRefusesIsSaidPlainlyAndLogged() {
        var notices = new ArrayList<String>(); var said = new ArrayList<String>();
        var harness = new ApprovalTestHarness(() -> Optional.of(owner), ignored -> current::get, Runnable::run,
                (player, text) -> notices.add(text));
        harness.approvals.spokenOutcomes((who, text) -> { assertEquals(target, who); said.add(text); });
        owner.refusal = "player_lacks_items";
        harness.approvals.prepare(target, ask(), Optional.of(information));
        assertTrue(harness.click(target, true));
        assertEquals(List.of("You don't seem to have that to hand, so nothing changed hands."), said);
        assertEquals(List.of("That offer did not go ahead: the player does not have it to give."), notices);
        assertTrue(owner.submitted.isEmpty());
    }
    @Test void aDeclinedOfferIsNotSpokenAsARefusal() {
        var said = new ArrayList<String>();
        fixture.approvals.spokenOutcomes((who, text) -> said.add(text));
        offer();
        assertTrue(fixture.click(target, false));
        assertTrue(said.isEmpty());
    }
    @Test void unreadableCorrelationShowsNoButtonAndCannotConsumeAnOwnerDecision() throws Exception {
        sql("DROP TABLE epicai_minds_paid_talk_offers"); offer();
        assertTrue(fixture.shown.isEmpty()); assertEquals(0, owner.decisionCalls);
        assertFalse(fixture.approvals.ready(target).join());
    }
    @Test void unavailablePaymentHistoryCannotArmThePhysicalGiftBeforeShowingAnOffer() throws Exception {
        sql("DROP TABLE epicai_minds_paid_talk_offers");
        fixture.approvals.prepare(target, ask(), Optional.empty(), true);
        assertTrue(owner.approvals.isEmpty());
        assertTrue(fixture.shown.isEmpty());
        assertEquals(0, owner.decisionCalls);
    }
    @Test void failedBeginAfterDisplayNeverCallsTheOwner() throws Exception {
        offer(); assertTrue(fixture.shown.containsKey(target.playerId()));
        sql("DROP TABLE epicai_minds_paid_talk_offers");
        assertTrue(fixture.click(target, true)); assertEquals(0, owner.decisionCalls);
    }
    @Test void lostDecisionReplyCanOnlyReadTheOriginalOfferAndNeverResubmit() {
        owner.loseDecisionReply = true; offer();
        UUID original = fixture.shown.get(target.playerId()).offer().id();
        assertTrue(fixture.click(target, true)); fixture.approvals.sweep(target); fixture.approvals.sweep(target);
        fixture.recovery.sweep();
        assertEquals(1, owner.decisionCalls); assertEquals(1, owner.submitted.size());
        assertTrue(owner.approvalReads.stream().allMatch(original::equals));
        assertTrue(fixture.recalled(target).isEmpty());
    }
    @Test void endAndReopenWithTheSameIdentityCannotReviveAnOldConversationTicket() {
        AtomicReference<AtomicBoolean> ticket = new AtomicReference<>(new AtomicBoolean(true));
        var guarded = new ApprovalTestHarness(() -> Optional.of(owner), ignored -> {
            AtomicBoolean captured = ticket.get(); return captured::get;
        }, Runnable::run, (player, text) -> { });
        guarded.approvals.prepare(target, ask(), Optional.of(information));
        ticket.get().set(false); ticket.set(new AtomicBoolean(true));
        assertFalse(guarded.click(target, true)); assertEquals(0, owner.decisionCalls);
    }
    @Test void anAcknowledgedBeginArrivingAfterCloseCannotDispatchOrRestoreConsent() throws Exception {
        var tasks = new ArrayDeque<Runnable>();
        var waiting = new ApprovalTestHarness(() -> Optional.of(owner), ignored -> current::get,
                Runnable::run, (player, text) -> { }, work -> {
                    var done = new CompletableFuture<Void>();
                    tasks.add(() -> { try { work.run(); done.complete(null); } catch (Throwable failure) { done.completeExceptionally(failure); } });
                    return done;
                });
        waiting.approvals.prepare(target, ask(), Optional.of(information)); tasks.removeFirst().run();
        UUID id = waiting.shown.get(target.playerId()).offer().id();
        assertTrue(waiting.click(target, true)); waiting.close(); tasks.removeFirst().run();
        assertEquals(0, owner.decisionCalls);
        assertEquals(PaidTalkOfferStore.Phase.SUBMITTING, waiting.store.get(id).orElseThrow().phase());
    }
    @Test void aDefiniteDeclineReleasesOnlyThatOriginalCorrelation() throws Exception {
        offer(); UUID original = fixture.shown.get(target.playerId()).offer().id();
        fixture.click(target, false);
        assertEquals(PaidTalkOfferStore.Phase.NO_TRANSFER, fixture.store.get(original).orElseThrow().phase());
        assertTrue(fixture.approvals.ready(target).join()); assertTrue(fixture.recalled(target).isEmpty());
    }
    @Test void failedReceiptWriteKeepsTheSaleBlockedAndRestartReadsWithoutReissuing() throws Exception {
        offer(); fixture.click(target, true); owner.end(true, "exchange_completed");
        sql("ALTER TABLE epicai_minds_character_memories ADD CONSTRAINT no_receipt CHECK(topic <> 'paid_talk')");
        fixture.recovery.sweep();
        assertFalse(fixture.approvals.ready(target).join()); assertTrue(fixture.recalled(target).isEmpty());
        sql("ALTER TABLE epicai_minds_character_memories DROP CONSTRAINT no_receipt");
        try (var reopened = fixture.reopenedRecovery()) {
            reopened.sweep(); reopened.sweep();
            assertTrue(reopened.ready(target).join());
        }
        assertEquals(1, fixture.recalled(target).size());
        assertEquals(1, owner.decisionCalls); assertEquals(List.of(owner.lastId), fixture.soldBy);
    }
    @Test void anUnknownEconomyReportKeepsItsOriginalIdAndExactDurableReceiptForRecovery() throws Exception {
        offer(); fixture.click(target, true); owner.end(true, "exchange_completed"); fixture.report = false;
        fixture.recovery.sweep(); assertEquals(1, fixture.recalled(target).size());
        assertFalse(fixture.approvals.ready(target).join());
        fixture.now = fixture.now.plusSeconds(20); fixture.report = true; fixture.recovery.sweep();
        assertEquals(List.of(owner.lastId), fixture.soldBy); assertTrue(fixture.approvals.ready(target).join());
        assertEquals(1, fixture.recalled(target).size()); assertEquals(1, owner.decisionCalls);
    }
    @Test void reviewDominatesEvenAnAttachedPreviouslyCompletedStatus() {
        offer(); fixture.click(target, true); owner.end(true, "exchange_completed");
        owner.forcedState = ResidentActionPort.ApprovalState.REVIEW_REQUIRED; fixture.recovery.sweep();
        assertTrue(fixture.recalled(target).isEmpty()); assertFalse(fixture.approvals.ready(target).join());
        assertEquals(1, owner.decisionCalls);
    }
    @Test void delayedCompletionMustNotUnlockInformationLearnedAfterTheOriginalOffer() {
        offer(); fixture.click(target, true); owner.end(true, "exchange_completed");
        var offeredAt = fixture.now; fixture.now = fixture.now.plusSeconds(30); fixture.recovery.sweep();
        assertEquals(offeredAt, fixture.recalled(target).getFirst().source().occurredAt(),
                "Recovery time must not enlarge the information that the player bought");
    }
}
