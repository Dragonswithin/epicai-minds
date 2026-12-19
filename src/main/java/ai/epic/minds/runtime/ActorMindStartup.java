package ai.epic.minds.runtime;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Owns one asynchronous preparation and server-thread activation of {@link ActorMindService}.
 *
 * <p>A dedicated daemon worker executes {@code prepare}, including blocking JDBC construction
 * and schema work. The supplied dispatcher schedules each callback once on the Paper server
 * thread. Activation and failure callbacks must return promptly; the lifecycle guard serializes
 * them against {@link #close} so an invalidated service cannot register afterward. The supplier
 * owns cleanup of resources acquired before it returns a service or throws.
 *
 * <p>This helper owns the returned service throughout its lifetime. Close invalidates pending
 * callbacks immediately and never joins the preparation worker. Unactivated and late services
 * close on that worker; an activated service closes on the caller's thread under its nonblocking
 * close contract. The worker drains service-close initiation before terminating; asynchronous
 * repository cleanup remains owned by the service and its failures receive a bounded log entry.
 * There is no retry or retained snapshot. Startup failures reach the main-thread failure callback
 * when dispatch is available
 * and the future returned by {@link #start}; dispatch failures reach that future and a bounded
 * log entry containing only the exception type. Raw exception messages are not logged here.
 */
public final class ActorMindStartup implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(ActorMindStartup.class.getName());

    /** Mutually exclusive service-ownership states protected by the lifecycle guard. */
    private enum State { NEW, PREPARING, PENDING, ACTIVE, FAILED, CLOSED }

    private final Object lifecycle = new Object();
    private final Supplier<ActorMindService> prepare;
    private final Consumer<Runnable> dispatchMain;
    private final Consumer<ActorMindService> activate;
    private final Consumer<Throwable> failure;
    private final CompletableFuture<Void> completion = new CompletableFuture<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "EpicAI-Minds-memory-startup");
        thread.setDaemon(true);
        return thread;
    });
    private State state = State.NEW;
    private ActorMindService owned;

    /** Configures lifecycle callbacks without starting threads, JDBC, or service registration. */
    public ActorMindStartup(
            Supplier<ActorMindService> prepare,
            Consumer<Runnable> dispatchMain,
            Consumer<ActorMindService> activate,
            Consumer<Throwable> failure
    ) {
        this.prepare = Objects.requireNonNull(prepare, "prepare");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.activate = Objects.requireNonNull(activate, "activate");
        this.failure = Objects.requireNonNull(failure, "failure");
    }

    /**
     * Starts exactly one preparation; cancellation of the returned observation does not close it.
     *
     * @return completion after activation, or a failure including inability to dispatch to Paper
     * @throws IllegalStateException when called more than once or after close
     */
    public CompletableFuture<Void> start() {
        synchronized (lifecycle) {
            if (state != State.NEW) {
                throw new IllegalStateException("Actor memory startup can only run once.");
            }
            state = State.PREPARING;
            worker.execute(this::prepareService);
        }
        return completion.copy();
    }

    private void prepareService() {
        ActorMindService prepared;
        try {
            prepared = Objects.requireNonNull(prepare.get(), "prepared service");
        } catch (Throwable problem) {
            synchronized (lifecycle) {
                if (state == State.CLOSED) {
                    return;
                }
                state = State.FAILED;
            }
            completion.completeExceptionally(problem);
            dispatch(() -> notifyFailure(problem));
            return;
        }
        boolean late;
        synchronized (lifecycle) {
            late = state == State.CLOSED;
            if (!late) {
                owned = prepared;
                state = State.PENDING;
            }
        }
        if (late) {
            closeService(prepared);
            return;
        }
        dispatch(this::activatePrepared);
    }

    private void activatePrepared() {
        Throwable problem = null;
        synchronized (lifecycle) {
            if (state != State.PENDING) {
                return;
            }
            try {
                activate.accept(owned);
                if (state != State.CLOSED) {
                    state = State.ACTIVE;
                }
            } catch (Throwable activationFailure) {
                problem = activationFailure;
                if (state != State.CLOSED) {
                    ActorMindService abandoned = owned;
                    owned = null;
                    state = State.FAILED;
                    worker.execute(() -> closeService(abandoned));
                }
            }
        }
        if (problem == null) {
            completion.complete(null);
        } else {
            completion.completeExceptionally(problem);
            notifyFailure(problem);
        }
    }

    private void dispatch(Runnable callback) {
        try {
            dispatchMain.accept(callback);
        } catch (Throwable dispatchFailure) {
            ActorMindService abandoned;
            synchronized (lifecycle) {
                if (state == State.CLOSED) {
                    return;
                }
                abandoned = owned;
                owned = null;
                state = State.FAILED;
            }
            if (abandoned != null) {
                closeService(abandoned);
            }
            completion.completeExceptionally(dispatchFailure);
            logType("could not dispatch its main-thread callback", dispatchFailure);
        }
    }

    private void notifyFailure(Throwable problem) {
        synchronized (lifecycle) {
            if (state != State.FAILED) {
                return;
            }
            try {
                failure.accept(problem);
            } catch (Throwable callbackFailure) {
                if (callbackFailure != problem) {
                    problem.addSuppressed(callbackFailure);
                }
                logType("failure callback failed", callbackFailure);
            }
        }
    }

    /** Invalidates startup without waiting for JDBC; the helper closes its service exactly once. */
    @Override
    public void close() {
        ActorMindService active = null;
        synchronized (lifecycle) {
            if (state == State.CLOSED) {
                return;
            }
            State prior = state;
            state = State.CLOSED;
            if (owned != null) {
                ActorMindService abandoned = owned;
                owned = null;
                if (prior == State.ACTIVE) {
                    active = abandoned;
                } else {
                    worker.execute(() -> closeService(abandoned));
                }
            }
            worker.shutdown();
        }
        if (active != null) {
            closeService(active);
        }
        completion.cancel(false);
    }

    private static void closeService(ActorMindService service) {
        try {
            Objects.requireNonNull(service.closeAsync(), "service cleanup future")
                    .whenComplete((ignored, cleanupFailure) -> {
                        if (cleanupFailure != null) {
                            logType("service cleanup failed", cleanupFailure);
                        }
                    });
        } catch (Throwable cleanupFailure) {
            logType("service cleanup failed", cleanupFailure);
        }
    }

    private static void logType(String operation, Throwable problem) {
        LOGGER.warning("Actor memory startup " + operation + " ("
                + problem.getClass().getSimpleName() + ").");
    }
}
