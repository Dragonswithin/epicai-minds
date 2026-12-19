package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.minds.runtime.budget.SpendPacing;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Covers {@link ConversationMemoryHandover}: which finished turns reach {@link ConversationMemoryWriter},
 * and on which thread. Each case builds one session with a few published turns and checks the writer
 * was or was not asked, and that the turns were taken from the session either way.
 */
final class ConversationMemoryHandoverTest {
    private static final UUID PLAYER = new UUID(0, 1);
    private static final UUID ACTOR = new UUID(0, 2);
    private static final UUID CHARACTER = new UUID(0, 3);
    private static final Instant NOW = Instant.parse("2026-11-22T12:00:00Z");

    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final PlayerDialoguePort port = mock(PlayerDialoguePort.class);
    private final List<Runnable> posted = new ArrayList<>();
    private boolean serverThread = true;
    private boolean closed;
    private int pacing;
    private final ConversationMemoryHandover handover = new ConversationMemoryHandover(writer, port, posted::add,
            () -> serverThread, () -> closed, player -> pacing);
    private final DialogueSession session = new DialogueSession(new DialogueTarget(ACTOR, CHARACTER, UUID.randomUUID(),
            PLAYER, "Visitor", "Resident"), new Gathering(ACTOR, null, null));

    ConversationMemoryHandoverTest() {
        when(port.permitted(PLAYER)).thenReturn(true);
    }

    @Test
    void aTalkWithThePlayersLinesIsRemembered() {
        var turns = said(3);
        handover.remember(session);
        verify(writer).remember(eq(session.target), eq(turns), any());
        assertEquals(0, session.unrememberedTurns());
    }

    @Test
    void nothingIsAskedAtShutdownForAnUnansweredFirstWordOrResidentOnlyTurns() {
        closed = true;
        said(3);
        handover.remember(session);
        closed = false;
        session.firstWordUnanswered = true;
        said(3);
        handover.remember(session);
        session.firstWordUnanswered = false;
        session.keepForMemory(new PublishedDialogue(UUID.randomUUID(), ACTOR, CHARACTER, PLAYER, "Sam", "[came up]",
                "Hello there.", NOW, false));
        handover.remember(session);
        verify(writer, never()).remember(any(), any(), any());
        assertEquals(0, session.unrememberedTurns());
    }

    @Test
    void pacingsMemoryStepDropsAShortTalkButNotALongerOne() {
        pacing = SpendPacing.MEMORY;
        said(ConversationMemoryHandover.THINNED_MEMORY_TURNS - 1);
        handover.remember(session);
        verify(writer, never()).remember(any(), any(), any());
        var longer = said(ConversationMemoryHandover.THINNED_MEMORY_TURNS);
        handover.remember(session);
        verify(writer).remember(eq(session.target), eq(longer), any());
    }

    @Test
    void aPlayerNoLongerPermittedIsNotRemembered() {
        when(port.permitted(PLAYER)).thenReturn(false);
        said(3);
        handover.remember(session);
        verify(writer, never()).remember(any(), any(), any());
    }

    @Test
    void offTheServerThreadTheRequestIsPostedThere() {
        serverThread = false;
        var turns = said(3);
        handover.remember(session);
        verify(writer, never()).remember(any(), any(), any());
        assertEquals(1, posted.size());
        posted.getFirst().run();
        verify(writer).remember(eq(session.target), eq(turns), any());
    }

    private List<PublishedDialogue> said(int count) {
        List<PublishedDialogue> turns = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            var turn = new PublishedDialogue(UUID.randomUUID(), ACTOR, CHARACTER, PLAYER, "Sam", "Line " + index + ".",
                    "Reply " + index + ".", NOW.plusSeconds(index));
            session.keepForMemory(turn);
            turns.add(turn);
        }
        return turns;
    }
}
