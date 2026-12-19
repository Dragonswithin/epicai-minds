package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.HoldWait.Step;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort.Standing;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link HoldWait}: which pending reasons an opening turn waits for, when the
 * player is told, and when the turn is given up. Pure policy on handed-in tick counts; nothing
 * here reads a hold or a clock.
 */
final class HoldWaitTest {
    @Test
    void aHoldInForceProceedsAtOnceAndWasNeverWaitedFor() {
        HoldWait wait = new HoldWait();

        assertEquals(Step.PROCEED, wait.advance(Standing.EFFECTIVE, 0));
        assertFalse(wait.everWaited());
    }

    @Test
    void aResidentOnlyBeingStoppedOrOneThatWillNotComeFreeSoonIsNotWaitedFor() {
        for (String code : List.of("stopping", "in_bed", "on_duty", "reflex")) {
            HoldWait wait = new HoldWait();
            assertEquals(Step.PROCEED, wait.advance(Standing.pending(code), 0), code);
            assertFalse(wait.everWaited(), code);
        }
    }

    @Test
    void finishingATaskIsWaitedForThenToldOnceThenGivenUp() {
        HoldWait wait = new HoldWait();
        Standing chest = Standing.pending("finishing_chest_trip");

        assertEquals(Step.WAIT, wait.advance(chest, 0));
        assertEquals(Step.WAIT, wait.advance(chest, HoldWait.TELL_TICKS - 1));
        assertEquals(Step.TELL, wait.advance(chest, 1));
        assertEquals(Step.WAIT, wait.advance(chest, 20), "told only once");
        assertEquals(Step.WAIT, wait.advance(chest, HoldWait.GIVE_UP_TICKS - HoldWait.TELL_TICKS - 21));
        assertEquals(Step.GIVE_UP, wait.advance(chest, 1));
        assertTrue(wait.everWaited());
    }

    @Test
    void aResidentThatStopsMidWaitProceedsAndIsKnownToHaveBeenCarriedOn() {
        HoldWait wait = new HoldWait();

        assertEquals(Step.WAIT, wait.advance(Standing.pending("finishing_pickup"), 0));
        assertEquals(Step.PROCEED, wait.advance(Standing.EFFECTIVE, 20));
        assertTrue(wait.everWaited());
    }

    @Test
    void aReasonThisBuildDoesNotKnowIsWaitedForAndReadsAsAChore() {
        assertTrue(HoldWait.waitsFor("finishing_something_new"));
        assertEquals("finishing a chore", HoldWait.doing("finishing_something_new"));
        assertEquals("fetching something from a chest", HoldWait.doing("finishing_chest_trip"));
        assertEquals("settling a trade with a neighbour", HoldWait.doing("finishing_trade"));
        assertEquals("finishing a chore", HoldWait.doing("stopping"));
    }
}
