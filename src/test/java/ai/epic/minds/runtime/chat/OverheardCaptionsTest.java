package ai.epic.minds.runtime.chat;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class OverheardCaptionsTest {
    private final AtomicLong tick = new AtomicLong();
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final List<String> sent = new ArrayList<>();
    private final UUID listener = UUID.randomUUID(), near = UUID.randomUUID(), far = UUID.randomUUID();
    private final OverheardCaptions captions = new OverheardCaptions(tick::get, main::get,
            (player, words) -> sent.add(player + ":" + words), MindsChatPresentation.defaults());

    @Test void nearestEligibleCapturedSourceWinsAndRevalidationCanRevokeIt() {
        AtomicBoolean valid = new AtomicBoolean(true);
        captions.offer(listener, far, "Far conversation", () -> 12);
        captions.offer(listener, near, "Near conversation", () -> valid.get() ? 2 : Double.NaN);
        captions.tick(); assertEquals(listener + ":Near conversation", sent.getLast());
        valid.set(false); tick.set(20); captions.tick();
        assertEquals(listener + ":Far conversation", sent.getLast());
        assertEquals(2, sent.size());
    }

    @Test void lateOrUncapturedPlayersNeverReceiveAnythingAndPermissionOrSourceLossClears() {
        UUID lateJoin = UUID.randomUUID(); AtomicBoolean permitted = new AtomicBoolean(true);
        captions.offer(listener, near, "Private captured words", () -> permitted.get() ? 1 : -1);
        captions.tick(); permitted.set(false); tick.set(20); captions.tick();
        assertEquals(List.of(listener + ":Private captured words", listener + ":"), sent);
        assertTrue(sent.stream().noneMatch(line -> line.startsWith(lateJoin.toString())));
        tick.set(40); captions.tick(); assertEquals(2, sent.size());
        assertFalse(captions.offer(lateJoin, near, "Unknown source", () -> Double.NaN));
    }

    @Test void pagesRemainReadableAdvanceAndFinishWithoutChatOrTruncation() {
        String line = "A long sentence about the village path and its doors. ".repeat(8).strip();
        var pages = OverheardCaptions.split(line, 120);
        assertEquals(line, String.join(" ", pages));
        assertTrue(pages.size() > 1);
        captions.offer(listener, near, line, () -> 1);
        captions.tick(); String first = sent.getLast();
        tick.set(20); captions.tick(); assertEquals(first, sent.getLast());
        tick.set(200); captions.tick(); assertNotEquals(first, sent.getLast());
        for (int i = 2; i <= pages.size(); i++) { tick.set(200L * i); captions.tick(); }
        assertEquals(listener + ":", sent.getLast());
        for (String page : pages) { assertTrue(sent.contains(listener + ":" + page)); }
    }

    @Test void closeBackwardClockAndWrongThreadCannotContinueOrAdmitNewDelivery() {
        captions.offer(listener, near, "Short line", () -> 1); captions.tick();
        tick.set(-1); captions.tick(); assertEquals(listener + ":", sent.getLast());
        captions.offer(listener, near, "Again", () -> 1); captions.tick(); captions.close();
        int before = sent.size(); tick.set(100); captions.tick();
        assertFalse(captions.offer(listener, near, "After close", () -> 1)); assertEquals(before, sent.size());
        main.set(false); assertFalse(captions.offer(listener, near, "Off thread", () -> 1));
    }

    @Test void stateAndLifetimeAreBoundedAndFailingEvidenceDoesNotBroadcast() {
        for (int i = 0; i < OverheardCaptions.MAX_SOURCES; i++) {
            assertTrue(captions.offer(listener, UUID.randomUUID(), "Line " + i, () -> 1));
        }
        assertFalse(captions.offer(listener, UUID.randomUUID(), "Too many", () -> 1));
        captions.tick(); tick.set(OverheardCaptions.MAX_AGE_TICKS); captions.tick();
        assertEquals(listener + ":", sent.getLast());
        assertFalse(captions.offer(listener, near, "Missing evidence", () -> { throw new IllegalStateException(); }));
    }

    @Test void aGuardThatClosesTheOwnerCannotAdmitOrPublishAfterItsCallbackReturns() {
        assertFalse(captions.offer(listener, near, "Closed during capture", () -> { captions.close(); return 1; }));
        captions.tick();
        assertTrue(sent.isEmpty());
    }
    @Test void aNewLineCannotReplaceTheCurrentSourceBeforeItsReadableHold() {
        captions.offer(listener, near, "First readable line", () -> 1); captions.tick();
        tick.set(20); captions.offer(listener, near, "Second readable line", () -> 1); captions.tick();
        assertEquals(listener + ":First readable line", sent.getLast());
        tick.set(100); captions.tick();
        assertEquals(listener + ":Second readable line", sent.getLast());
    }

    @Test void naturalEndDrainsOnlyCapturedWordsWhileAbortAndReplacementClearImmediately() {
        captions.offer(listener, near, "Accepted final words", () -> 1); captions.endSource(near);
        captions.tick(); assertEquals(listener + ":Accepted final words", sent.getLast());
        captions.offer(listener, near, "New conversation", () -> 1); captions.tick();
        assertEquals(listener + ":New conversation", sent.getLast());
        captions.closeSource(near); assertEquals(listener + ":", sent.getLast());
        int after = sent.size(); tick.set(200); captions.tick(); assertEquals(after, sent.size());
    }

    @Test void closingOneSourceDoesNotDropTheOtherNearestCandidateAndReentrantCloseCannotReadmit() {
        captions.offer(listener, far, "Other talk", () -> 4);
        captions.offer(listener, near, "Closing talk", () -> 1); captions.tick();
        captions.closeSource(near); captions.tick(); assertEquals(listener + ":Other talk", sent.getLast());
        assertFalse(captions.offer(listener, near, "Closed while capturing", () -> { captions.closeSource(near); return 1; }));
    }

    @Test void pendingLinesStayBoundedToTheLatestWithoutChangingTheReadableCurrentLine() {
        captions.offer(listener, near, "Current line", () -> 1); captions.tick();
        for (int i = 0; i < 100; i++) { captions.offer(listener, near, "Pending " + i, () -> 1); }
        tick.set(20); captions.tick(); assertEquals(listener + ":Current line", sent.getLast());
        tick.set(100); captions.tick(); assertEquals(listener + ":Pending 99", sent.getLast());
    }

}
