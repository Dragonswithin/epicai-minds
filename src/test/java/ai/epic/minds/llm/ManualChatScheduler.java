package ai.epic.minds.llm;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Owns a deterministic monotonic clock and queued executor for local-chat scheduling tests.
 * Tests explicitly advance time, dispatch immediate work, and run due timers independently so
 * delayed deadline callbacks can be reproduced without threads or sleeps. All access is confined
 * to the test thread. Periodic scheduling is unsupported because the provider uses one-shot work.
 * Zero-delay scheduled work joins the immediate queue; cancellation removes its retained node
 * just like the provider's remove-on-cancel scheduler. Shutdown-now discards and cancels queued
 * work; no resources exist outside this in-memory fixture.
 */
final class ManualChatScheduler extends AbstractExecutorService implements ScheduledExecutorService, LongSupplier {
    private final ArrayDeque<Runnable> immediate = new ArrayDeque<>();
    private final PriorityQueue<Timer<?>> timers = new PriorityQueue<>();
    private long now;
    private long sequence;
    private boolean shutdown;

    void advance(Duration elapsed) {
        if (elapsed.isNegative()) {
            throw new IllegalArgumentException("Test time must be monotonic.");
        }
        now += elapsed.toNanos();
    }

    void runImmediate() {
        while (!immediate.isEmpty()) {
            immediate.removeFirst().run();
        }
    }

    void runDueTimers() {
        while (!timers.isEmpty() && timers.peek().due <= now) {
            timers.remove().run();
        }
    }

    int pendingTasks() {
        return immediate.size() + (int) timers.stream().filter(timer -> !timer.isDone()).count();
    }

    @Override
    public long getAsLong() {
        return now;
    }

    @Override
    public void execute(Runnable command) {
        requireOpen();
        immediate.addLast(command);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        return schedule(Executors.callable(command, null), delay, unit);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
        requireOpen();
        Timer<V> timer = new Timer<>(callable, now + Math.max(0, unit.toNanos(delay)), sequence++);
        if (delay <= 0) {
            immediate.addLast(timer);
        } else {
            timers.add(timer);
        }
        return timer;
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
        throw new UnsupportedOperationException("Periodic work is outside the chat scheduling contract.");
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
        throw new UnsupportedOperationException("Periodic work is outside the chat scheduling contract.");
    }

    @Override
    public void shutdown() {
        shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
        shutdown = true;
        List<Runnable> abandoned = new ArrayList<>(immediate);
        abandoned.addAll(timers);
        immediate.clear();
        timers.clear();
        abandoned.forEach(task -> {
            if (task instanceof ManualChatScheduler.Timer<?> timer) {
                timer.cancel(false);
            }
        });
        return abandoned;
    }

    @Override
    public boolean isShutdown() {
        return shutdown;
    }

    @Override
    public boolean isTerminated() {
        return shutdown && pendingTasks() == 0;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        return isTerminated();
    }

    private void requireOpen() {
        if (shutdown) {
            throw new RejectedExecutionException("Test scheduler is closed.");
        }
    }

    /** One cancellable deadline ordered by due time and submission order on the fixture clock. */
    private final class Timer<V> extends FutureTask<V> implements ScheduledFuture<V> {
        private final long due;
        private final long order;

        private Timer(Callable<V> action, long due, long order) {
            super(action);
            this.due = due;
            this.order = order;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled = super.cancel(mayInterruptIfRunning);
            if (cancelled) {
                immediate.remove(this);
                timers.remove(this);
            }
            return cancelled;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(due - now, TimeUnit.NANOSECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            if (other instanceof ManualChatScheduler.Timer<?> timer) {
                int byTime = Long.compare(due, timer.due);
                return byTime == 0 ? Long.compare(order, timer.order) : byTime;
            }
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }
    }
}
