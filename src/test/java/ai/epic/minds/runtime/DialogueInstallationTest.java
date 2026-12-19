package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import ai.epic.minds.runtime.dialogue.MindsOperatorCommand;
import ai.epic.minds.runtime.dialogue.PaperPlayerDialogue;
import ai.epic.minds.runtime.dialogue.PaperTalkGestures;
import ai.epic.minds.runtime.dialogue.PlayerDialogueService;
import ai.epic.minds.runtime.village.VillageTalk;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Offline checks of what {@link DialogueInstallation} does with its owners and tasks when it is
 * closed: the recurring tasks stop before the sessions and their holds are closed, every owner
 * gets one close attempt even after another fails, the first failure is the one reported, and a
 * second close does nothing. The owners are mocks handed to the package-private constructor;
 * nothing is composed, scheduled or started, so {@code install} itself is not exercised here.
 */
final class DialogueInstallationTest {
    private final PaperPlayerDialogue adapter = mock(PaperPlayerDialogue.class);
    private final PaperTalkGestures gestures = mock(PaperTalkGestures.class);
    private final MindsOperatorCommand command = mock(MindsOperatorCommand.class);
    private final PlayerDialogueService dialogue = mock(PlayerDialogueService.class);
    private final VillageTalk villageTalk = mock(VillageTalk.class);
    private final BukkitTask sweeps = mock(BukkitTask.class);
    private final BukkitTask villageSweeps = mock(BukkitTask.class);
    private final BukkitTask hearingPolls = mock(BukkitTask.class);

    @Test
    void closingCancelsTheTasksBeforeItClosesTheOwnersAndDoesSoOnce() {
        DialogueInstallation installation = new DialogueInstallation(adapter, gestures, command, dialogue, villageTalk,
                sweeps, villageSweeps, hearingPolls);

        assertDoesNotThrow(installation::close);

        InOrder cleanup = inOrder(villageSweeps, villageTalk, hearingPolls, sweeps, gestures, command, adapter, dialogue);
        cleanup.verify(villageSweeps).cancel();
        cleanup.verify(villageTalk).close();
        cleanup.verify(hearingPolls).cancel();
        cleanup.verify(sweeps).cancel();
        cleanup.verify(gestures).close();
        cleanup.verify(command).close();
        cleanup.verify(adapter).close();
        cleanup.verify(dialogue).close();

        assertDoesNotThrow(installation::close);
        verifyNoMoreInteractions(villageSweeps, villageTalk, hearingPolls, sweeps, gestures, command, adapter, dialogue);
    }

    @Test
    void everyOwnerIsAttemptedAfterAFailureAndTheFirstFailureIsTheOneThrown() {
        doThrow(new IllegalStateException("private adapter failure")).when(adapter).close();
        doThrow(new IllegalArgumentException("private session failure")).when(dialogue).close();
        DialogueInstallation installation = new DialogueInstallation(adapter, null, null, dialogue, null, sweeps, null, null);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, installation::close);

        assertEquals(IllegalArgumentException.class, thrown.getSuppressed()[0].getClass());
        InOrder cleanup = inOrder(sweeps, adapter, dialogue);
        cleanup.verify(sweeps).cancel();
        cleanup.verify(adapter).close();
        cleanup.verify(dialogue).close();
        assertDoesNotThrow(installation::close);
        verifyNoMoreInteractions(sweeps, adapter, dialogue);
    }
}
