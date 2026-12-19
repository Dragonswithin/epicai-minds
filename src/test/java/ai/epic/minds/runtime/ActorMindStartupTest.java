package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Offline lifecycle checks for asynchronous memory-service preparation and disable races.
 *
 * <p>A manually drained queue stands in for Paper's scheduler and a mocked service records
 * cleanup ownership. Latches expose preparation boundaries without JDBC, inference, servers,
 * or timing sleeps; each test closes its startup owner and releases any blocked worker.
 */
final class ActorMindStartupTest {
    @Test
    void disableDuringPreparationReturnsPromptlyAndClosesLateServiceOffThread() throws Exception {
        ActorMindService service = newService();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch disposed = new CountDownLatch(1);
        AtomicReference<Thread> cleanupThread = new AtomicReference<>();
        AtomicInteger activated = new AtomicInteger();
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        doAnswer(call -> {
            cleanupThread.set(Thread.currentThread());
            disposed.countDown();
            return CompletableFuture.completedFuture(null);
        }).when(service).closeAsync();
        ActorMindStartup startup = new ActorMindStartup(() -> {
            entered.countDown();
            await(release);
            return service;
        }, callbacks::add, ignored -> activated.incrementAndGet(), ignored -> {});
        try {
            CompletableFuture<Void> result = startup.start();
            await(entered);

            assertTimeoutPreemptively(Duration.ofSeconds(1), startup::close);
            assertEquals(1, disposed.getCount());
            release.countDown();
            await(disposed);

            assertEquals(0, activated.get());
            assertTrue(callbacks.isEmpty());
            assertTrue(result.isCompletedExceptionally());
            assertTrue(cleanupThread.get().isDaemon());
            assertEquals("EpicAI-Minds-memory-startup", cleanupThread.get().getName());
            verify(service, times(1)).closeAsync();
        } finally {
            release.countDown();
            startup.close();
        }
    }

    @Test
    void queuedActivationAfterDisableCannotRegisterAndDisposesExactlyOnce() throws Exception {
        ActorMindService service = newService();
        CountDownLatch disposed = disposalSignal(service);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger activated = new AtomicInteger();
        ActorMindStartup startup = new ActorMindStartup(
                () -> service, callbacks::add, ignored -> activated.incrementAndGet(), ignored -> {});
        try {
            startup.start();
            Runnable activation = next(callbacks);

            startup.close();
            activation.run();
            await(disposed);

            assertEquals(0, activated.get());
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
        }
    }

    @Test
    void activationFailureClosesServiceAndReportsOnDispatcherThread() throws Exception {
        ActorMindService service = newService();
        CountDownLatch disposed = disposalSignal(service);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        IllegalStateException problem = new IllegalStateException("registration refused");
        AtomicReference<Throwable> reported = new AtomicReference<>();
        AtomicReference<Thread> reportingThread = new AtomicReference<>();
        ActorMindStartup startup = new ActorMindStartup(() -> service, callbacks::add,
                ignored -> { throw problem; }, failure -> {
                    reported.set(failure);
                    reportingThread.set(Thread.currentThread());
                });
        try {
            CompletableFuture<Void> result = startup.start();
            next(callbacks).run();
            await(disposed);

            assertSame(problem, assertThrows(CompletionException.class, result::join).getCause());
            assertSame(problem, reported.get());
            assertSame(Thread.currentThread(), reportingThread.get());
            startup.close();
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
        }
    }

    @Test
    void failedPreparationNotifiesOnlyWhileLifecycleIsCurrent() throws Exception {
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger failures = new AtomicInteger();
        ActorMindStartup startup = new ActorMindStartup(
                () -> { throw new IllegalStateException("database unavailable"); },
                callbacks::add, ignored -> {}, ignored -> failures.incrementAndGet());
        try {
            CompletableFuture<Void> result = startup.start();
            Runnable notification = next(callbacks);

            startup.close();
            notification.run();

            assertTrue(result.isCompletedExceptionally());
            assertEquals(0, failures.get());
        } finally {
            startup.close();
        }
    }

    @Test
    void preparationFailureIsDeliveredOnTheMainCallback() throws Exception {
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<Throwable> reported = new AtomicReference<>();
        IllegalStateException problem = new IllegalStateException("database unavailable");
        try (ActorMindStartup startup = new ActorMindStartup(() -> { throw problem; },
                callbacks::add, ignored -> {}, reported::set)) {
            CompletableFuture<Void> result = startup.start();
            Runnable notification = next(callbacks);
            assertNull(reported.get());

            notification.run();

            assertSame(problem, reported.get());
            assertSame(problem, assertThrows(CompletionException.class, result::join).getCause());
        }
    }

    @Test
    void dispatcherRejectionFailsFutureAndClosesUnregisteredService() {
        ActorMindService service = newService();
        CountDownLatch disposed = disposalSignal(service);
        AtomicInteger activated = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        RejectedExecutionException rejection = new RejectedExecutionException("scheduler closed");
        ActorMindStartup startup = new ActorMindStartup(() -> service,
                ignored -> { throw rejection; }, ignored -> activated.incrementAndGet(),
                ignored -> failures.incrementAndGet());
        try {
            CompletableFuture<Void> result = startup.start();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertSame(rejection, assertThrows(CompletionException.class, result::join).getCause());
            });
            await(disposed);
            assertEquals(0, activated.get());
            assertEquals(0, failures.get());
            startup.close();
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
        }
    }

    @Test
    void activatedServiceBelongsToStartupAndRepeatedStartIsRejected() throws Exception {
        ActorMindService service = newService();
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<ActorMindService> activated = new AtomicReference<>();
        ActorMindStartup startup = new ActorMindStartup(
                () -> service, callbacks::add, activated::set, ignored -> {});
        try {
            CompletableFuture<Void> result = startup.start();
            assertThrows(IllegalStateException.class, startup::start);
            assertFalse(result.isDone());

            next(callbacks).run();

            result.join();
            assertSame(service, activated.get());
            startup.close();
            startup.close();
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
        }
    }

    @Test
    void disableInsideActivationCannotRestoreActiveOwnership() throws Exception {
        ActorMindService service = newService();
        CountDownLatch disposed = disposalSignal(service);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<ActorMindStartup> owner = new AtomicReference<>();
        ActorMindStartup startup = new ActorMindStartup(() -> service, callbacks::add,
                ignored -> owner.get().close(), ignored -> {});
        owner.set(startup);
        try {
            CompletableFuture<Void> result = startup.start();
            next(callbacks).run();
            await(disposed);

            assertTrue(result.isCompletedExceptionally());
            startup.close();
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
        }
    }

    @Test
    void shutdownObservesFailedCleanupWithoutWaitingOrLoggingExceptionDetails() throws Exception {
        ActorMindService service = newService();
        CompletableFuture<Void> cleanup = new CompletableFuture<>();
        when(service.closeAsync()).thenReturn(cleanup);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        BlockingQueue<LogRecord> records = new LinkedBlockingQueue<>();
        Logger logger = Logger.getLogger(ActorMindStartup.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getMessage().contains("service cleanup failed")) {
                    records.add(record);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        ActorMindStartup startup = new ActorMindStartup(
                () -> service, callbacks::add, ignored -> {}, ignored -> {});
        logger.addHandler(handler);
        try {
            CompletableFuture<Void> ready = startup.start();
            next(callbacks).run();
            ready.join();

            assertTimeoutPreemptively(Duration.ofSeconds(1), startup::close);
            assertFalse(cleanup.isDone());
            cleanup.completeExceptionally(new IllegalStateException("private database detail"));

            LogRecord record = records.poll(5, TimeUnit.SECONDS);
            assertNotNull(record);
            assertTrue(record.getMessage().contains("IllegalStateException"));
            assertFalse(record.getMessage().contains("private database detail"));
            assertNull(record.getThrown());
            verify(service, times(1)).closeAsync();
        } finally {
            startup.close();
            logger.removeHandler(handler);
            cleanup.complete(null);
        }
    }

    private static CountDownLatch disposalSignal(ActorMindService service) {
        CountDownLatch disposed = new CountDownLatch(1);
        doAnswer(call -> {
            disposed.countDown();
            return CompletableFuture.completedFuture(null);
        }).when(service).closeAsync();
        return disposed;
    }

    private static ActorMindService newService() {
        ActorMindService service = mock(ActorMindService.class);
        when(service.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        return service;
    }

    private static Runnable next(BlockingQueue<Runnable> callbacks) throws InterruptedException {
        Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertNotNull(callback, "startup must dispatch its bounded completion callback");
        return callback;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "worker did not reach the expected boundary");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for a worker boundary", interrupted);
        }
    }
}
