package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies the production scheduler's cancelled-task retention and shutdown policies directly.
 * One owned daemon executor receives only tasks delayed by a day, then cancels them immediately;
 * queue removal is synchronous and requires no timing sleeps or task execution. The executor is
 * always shut down. No provider, transport, socket, model, database, or server is created.
 */
final class BoundedChatSchedulerPolicyTest {
    @Test
    void cancelledDeadlinesLeaveTheRealSchedulerQueueImmediately() {
        ScheduledThreadPoolExecutor scheduler = BoundedChatLanguageModel.newScheduler();
        AtomicInteger executions = new AtomicInteger();
        try {
            assertTrue(scheduler.getRemoveOnCancelPolicy());
            assertFalse(scheduler.getExecuteExistingDelayedTasksAfterShutdownPolicy());
            for (int index = 0; index < 1000; index++) {
                ScheduledFuture<?> deadline = scheduler.schedule(() -> {
                    executions.incrementAndGet();
                }, 1, TimeUnit.DAYS);
                assertTrue(deadline.cancel(false));
                assertTrue(scheduler.getQueue().isEmpty());
            }
            assertEquals(0, executions.get());
        } finally {
            scheduler.shutdownNow();
        }
        assertTrue(scheduler.isShutdown());
        assertTrue(scheduler.getQueue().isEmpty());
        assertEquals(0, executions.get());
    }
}
