package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Result;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Status;
import ai.epic.villagers.api.VillagerEngagementService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of one conversation hold's request, report and release rules against a fake port,
 * including the operator line each change of outcome leaves and the busy resident a talk is not
 * opened with.
 * Session lifetime is covered by {@code PlayerDialogueConversationTest}; the Villagers mapping by
 * {@code VillagerConversationHoldsTest}. No Paper, Villagers or scheduler is started.
 */
final class ConversationHoldsTest {
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final ArrayDeque<Runnable> posted = new ArrayDeque<>();
    private final List<String> logs = new ArrayList<>();
    private final UUID player = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final UUID holdId = UUID.randomUUID();
    private final DialogueTarget target =
            new DialogueTarget(actor, UUID.randomUUID(), UUID.randomUUID(), player, "Sam", "Bob");
    private final FakePort port = new FakePort();
    private final ConversationHolds holds = new ConversationHolds(() -> Optional.of(port), main::get, posted::add,
            logs::add);

    @Test
    void requestStaysWellInsideVillagersLimitAndRenewsWellInsideTheRequest() {
        assertTrue(ConversationHolds.REQUEST_TICKS <= VillagerEngagementService.MAX_ENGAGEMENT_TICKS);
        assertTrue(ConversationHolds.RENEW_TICKS * 3 <= ConversationHolds.REQUEST_TICKS);
    }

    @Test
    void successfulHoldNamesThePlayerAsFocusTellsThePlayerNothingAndLogsItsOutcomeOnce() {
        ConversationHolds.Hold hold = holds.open(target);
        hold.renew();

        assertEquals(2, port.requests);
        assertEquals(actor, port.lastActor);
        assertEquals(player, port.lastFocus);
        assertEquals(ConversationHolds.REQUEST_TICKS, port.lastTicks);
        assertFalse(hold.busy());
        assertEquals(List.of(line("held", "accepted")), logs);
    }

    @Test
    void aResidentBusyAtTheFirstRequestIsLeftToTheCallerToExplain() {
        port.next = Result.refused(Status.BUSY, "resident_busy");
        ConversationHolds.Hold hold = holds.open(target);

        assertTrue(hold.busy(), "the talk should not be opened");
        assertEquals(List.of(line("busy", "resident_busy")), logs);
        hold.release();
        assertTrue(port.released.isEmpty(), "nothing was held");
    }

    @Test
    void aRenewalRefusedOnceHeldIsTheResidentHavingToGoAndIsNotToldAsAWalkOff() {
        ConversationHolds.Hold hold = holds.open(target);
        port.next = Result.refused(Status.BUSY, "resident_busy");
        hold.renew();

        assertFalse(hold.busy(), "only the first request decides whether a talk opens");
        assertEquals(line("busy", "resident_busy"), logs.getLast());
        assertEquals(Optional.of(new ResidentHoldPort.Leaving(ResidentHoldPort.HOLD_ENDED, Optional.empty(), 0, 0)),
                hold.leaving(), "no grace is known to stand");
        port.next = Result.refused(Status.CONFLICT, ResidentHoldPort.DAY_OVER);
        hold.renew();
        assertEquals(ResidentHoldPort.DAY_OVER, hold.leaving().orElseThrow().reasonCode());
        assertTrue(hold.leftFor().isEmpty(), "a talk once held was opened");
    }

    @Test
    void aFirstRequestRefusedForAnEndReasonIsNotOpenedAndIsNotToldAsAWalkOff() {
        port.next = Result.refused(Status.CONFLICT, ResidentHoldPort.FEEDS_NEIGHBOUR);
        ConversationHolds.Hold hold = holds.open(target);

        assertEquals(Optional.of(ResidentHoldPort.FEEDS_NEIGHBOUR), hold.leftFor());
        port.next = Result.refused(Status.CONFLICT, "resident_engaged");
        assertTrue(holds.open(target).leftFor().isEmpty(), "another plugin's hold still opens the talk unheld");
    }

    @Test
    void aHeldTalkReportsHowItsHoldStandsAndAnythingElseHasNothingToWaitFor() {
        ConversationHolds.Hold hold = holds.open(target);
        port.standing = Standing.pending("finishing_chest_trip");
        assertEquals(Standing.pending("finishing_chest_trip"), hold.standing());
        hold.standing();
        port.standing = Standing.EFFECTIVE;
        assertTrue(hold.standing().effective());
        assertEquals(List.of(line("held", "accepted"), line("pending", "finishing_chest_trip"),
                line("in_force", "stopped")), logs, "what kept the resident is logged once, and its stopping once");

        port.standing = Standing.pending("stopping");
        port.next = Result.refused(Status.CONFLICT, "resident_engaged");
        assertTrue(holds.open(target).standing().effective(), "a talk that is not held waits for nobody");
        hold.release();
        assertTrue(hold.standing().effective(), "nor does a hold that has been given up");
        port.next = Result.held(holdId, "accepted");
        ConversationHolds.Hold unreadable = holds.open(target);
        port.failure = new IllegalStateException("private provider detail");
        assertTrue(unreadable.standing().effective(), "nor one whose provider cannot be read");
    }

    @Test
    void conflictIsReportedOnceAndAHoldIsTakenWhenTheOtherPluginLetsGo() {
        port.next = Result.refused(Status.CONFLICT, "resident_engaged");
        ConversationHolds.Hold hold = holds.open(target);
        hold.renew();
        hold.renew();

        assertEquals(List.of(line("conflict", "resident_engaged")), logs);

        port.next = Result.held(holdId, "accepted");
        hold.renew();
        hold.release();

        assertEquals(List.of(line("conflict", "resident_engaged"), line("held", "accepted")), logs);
        assertEquals(List.of(holdId), port.released);
    }

    @Test
    void lostHoldIsReportedAndItsLastIdentityStillReleased() {
        port.next = Result.held(holdId, "accepted");
        ConversationHolds.Hold hold = holds.open(target);
        for (Status status : List.of(Status.NOT_FOUND, Status.UNAVAILABLE)) {
            port.next = Result.refused(status, "refused");
            hold.renew();
        }

        assertTrue(logs.contains(line("unavailable", "refused")));
        hold.release();
        assertEquals(List.of(holdId), port.released);
    }

    @Test
    void absentPortIsSilentAndRequestsNothing() {
        ConversationHolds absent = new ConversationHolds(Optional::empty, main::get, posted::add,
                logs::add);
        ConversationHolds.Hold hold = absent.open(target);
        hold.renew();
        hold.release();

        assertEquals(0, port.requests);
        assertTrue(logs.isEmpty());
    }

    @Test
    void offThreadNeverReachesThePortAndReleaseIsPostedToTheServerThread() {
        port.next = Result.held(holdId, "accepted");
        ConversationHolds.Hold hold = holds.open(target);
        main.set(false);
        hold.renew();
        hold.release();
        hold.release();

        assertEquals(1, port.requests);
        assertTrue(port.released.isEmpty());
        assertEquals(1, posted.size());

        main.set(true);
        posted.removeFirst().run();
        assertEquals(List.of(holdId), port.released);
        hold.renew();
        assertEquals(1, port.requests);
    }

    @Test
    void refusedPostOrFailedReleaseIsLoggedAndLeftToExpire() {
        port.next = Result.held(holdId, "accepted");
        ConversationHolds refusing = new ConversationHolds(() -> Optional.of(port), main::get, task -> {
            throw new RejectedExecutionException("disabled");
        }, logs::add);
        ConversationHolds.Hold rejected = refusing.open(target);
        main.set(false);
        rejected.release();
        main.set(true);
        assertEquals(1, releaseFailures());

        port.releaseResult = false;
        holds.open(target).release();
        assertEquals(2, releaseFailures());
    }

    @Test
    void providerExceptionsBecomeAnUnheldTalk() {
        port.failure = new IllegalStateException("private provider detail");
        ConversationHolds.Hold hold = holds.open(target);
        hold.release();

        assertEquals(List.of(line("unavailable", "hold_request_failed")), logs);
    }

    /** The operator line for one change of this conversation's hold outcome. */
    private String line(String outcome, String code) {
        return "Resident hold: outcome=" + outcome + " code=" + code + " player=" + player + " actor=" + actor;
    }

    private long releaseFailures() {
        return logs.stream().filter(line -> line.startsWith("A resident conversation hold could not be released"))
                .count();
    }

    /** Records requests and asserts the server-thread rule the real provider enforces. */
    private final class FakePort implements ResidentHoldPort {
        private Result next = Result.held(holdId, "accepted");
        private Standing standing = Standing.EFFECTIVE;
        private RuntimeException failure;
        private boolean releaseResult = true;
        private int requests;
        private UUID lastActor;
        private UUID lastFocus;
        private int lastTicks;
        private final List<UUID> released = new ArrayList<>();

        @Override
        public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
            assertTrue(main.get());
            if (failure != null) {
                throw failure;
            }
            requests++;
            lastActor = actorId;
            lastFocus = focusEntityId;
            lastTicks = maxTicks;
            return next;
        }

        @Override
        public Standing standing(UUID id) {
            assertTrue(main.get());
            if (failure != null) {
                throw failure;
            }
            return standing;
        }

        @Override
        public boolean release(UUID id) {
            assertTrue(main.get());
            released.add(id);
            return releaseResult;
        }
    }
}
