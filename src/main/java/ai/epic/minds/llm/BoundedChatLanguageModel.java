package ai.epic.minds.llm;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Admits bounded dialogue and memory-proposal work to one provider's chat transport.
 *
 * <p>{@link ChatAdmissionLimits#maxConcurrent()} HTTP exchanges run at once, with separate FIFO
 * dialogue and summary queues sharing a capacity bound. Dialogue wins the next free slot, but
 * after three consecutive dialogue requests a waiting summary runs. Active work is never preempted
 * for priority. Admission uses monotonic deadlines covering both queue and transport time; queue
 * waits have a second, shorter deadline. Overflow and every provider/protocol failure produce
 * correlated unavailable results. There is no retry, streaming publication, model discovery,
 * warmup or fallback. {@link ChatProtocol} owns the wire format and the meaning of each status.
 *
 * <p>Submission never performs HTTP or waits for a worker. A daemon scheduler dispatches and
 * enforces deadlines. Cancellation removes queued work or cancels only its own exchange before
 * dispatching another. This terminates local transport, not proof that remote inference ended.
 * Close stops admission, cancels admitted exchanges/timers and closes the transport without waiting.
 * Completion handlers must be nonblocking or explicitly asynchronous. No result is spoken,
 * remembered, or allowed to mutate an actor here. This instance owns its scheduler and transport.
 *
 * <p>A provider's failure is otherwise reduced to a generic dialogue outcome, so each change of
 * failure reason goes to the failure reporter once; a success, or a cache pre-warm that reached the
 * provider ({@link LanguageModelResult#PREWARMED}), rearms it and is never reported. The reporter receives
 * only stable reason codes, runs outside the admission lock and must not block. {@link #states} gives
 * the latest failure and the time of the latest usable reply on request, beside the places taken now;
 * a request turned away unsent, because the queue is full or this owner closed, is no provider failure
 * and is not in it.
 *
 * <p>Every result carries {@link ModelUsage}: the protocol's measured counts when a reply was read,
 * {@link ModelUsage#unknown()} when the request was sent and no reply was read (a deadline, a
 * transport failure, a close), and {@link ModelUsage#NONE} when nothing was sent, with the time
 * from admission in each case. A cancelled submission delivers no result at all, so its caller
 * must treat its cost as unknown.
 */
public final class BoundedChatLanguageModel implements LanguageModel {
    private final ChatTransport transport;
    private final ChatProtocol protocol;
    private final ChatAdmissionLimits limits;
    private final Consumer<String> failureReporter;
    private final ScheduledExecutorService scheduler;
    private final LongSupplier monotonicClock;
    private final ArrayDeque<Pending> dialogue = new ArrayDeque<>();
    private final ArrayDeque<Pending> summaries = new ArrayDeque<>();
    private final Set<Pending> active = new HashSet<>();
    private int dialogueStreak;
    private String reportedFailure;
    /** The latest failed request's reason and end, and the latest usable reply's, by the monotonic clock. */
    private String lastFailure;
    private long lastFailureAt;
    private boolean answeredBefore;
    private long lastAnswerAt;
    private boolean closed;

    public BoundedChatLanguageModel(ChatTransport transport, ChatProtocol protocol, ChatAdmissionLimits limits,
            Consumer<String> failureReporter) {
        this(transport, protocol, limits, failureReporter, newScheduler(), System::nanoTime);
    }

    /** Cancelled deadlines must leave the scheduler queue immediately, not accumulate to expiry. */
    static ScheduledThreadPoolExecutor newScheduler() {
        ScheduledThreadPoolExecutor result = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "EpicAI-Minds-chat");
            thread.setDaemon(true);
            return thread;
        });
        result.setRemoveOnCancelPolicy(true);
        result.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return result;
    }

    /** Injects a monotonic clock and owned scheduler for deterministic, network-free verification. */
    BoundedChatLanguageModel(ChatTransport transport, ChatProtocol protocol, ChatAdmissionLimits limits,
            Consumer<String> failureReporter, ScheduledExecutorService scheduler, LongSupplier monotonicClock) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.protocol = Objects.requireNonNull(protocol, "protocol");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.failureReporter = Objects.requireNonNull(failureReporter, "failureReporter");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.monotonicClock = Objects.requireNonNull(monotonicClock, "monotonicClock");
    }

    @Override
    public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest request) {
        Objects.requireNonNull(request, "request");
        Pending pending = new Pending(request, monotonicClock.getAsLong());
        synchronized (this) {
            if (closed) {
                return unavailable(request, "model_closed");
            }
            boolean slotFree = active.size() < limits.maxConcurrent();
            if (!slotFree && dialogue.size() + summaries.size() >= limits.queueCapacity()) {
                return unavailable(request, "model_queue_full");
            }
            if (slotFree) {
                active.add(pending);
                pending.deadline = scheduleDeadline(pending, limits.timeout().toNanos());
                pending.dispatch = scheduler.schedule(() -> dispatch(pending), 0, TimeUnit.NANOSECONDS);
            } else {
                pending.queued = true;
                queue(pending).addLast(pending);
                pending.deadline = scheduleDeadline(pending, limits.queueTimeout().toNanos());
            }
        }
        pending.result.whenComplete((ignored, failure) -> {
            if (pending.result.isCancelled()) {
                finish(pending, null, true);
            }
        });
        return pending.result;
    }

    private ScheduledFuture<?> scheduleDeadline(Pending pending, long nanoseconds) {
        return scheduler.schedule(() -> finish(pending,
                LanguageModelResult.unavailable(pending.request, "model_deadline_exceeded"), true),
                nanoseconds, TimeUnit.NANOSECONDS);
    }

    private void dispatch(Pending pending) {
        ChatTransport.Exchange exchange = null;
        try {
            synchronized (this) {
                if (closed || pending.finished || !active.contains(pending)) {
                    return;
                }
                long elapsed = monotonicClock.getAsLong() - pending.admittedAt;
                long remaining = limits.timeout().toNanos() - elapsed;
                if (remaining > 0 && (!pending.queued || elapsed < limits.queueTimeout().toNanos())) {
                    String body = protocol.encode(pending.request);
                    exchange = Objects.requireNonNull(transport.send(body, Duration.ofNanos(remaining)), "exchange");
                    pending.exchange = exchange;
                }
            }
            if (exchange == null) {
                finish(pending, LanguageModelResult.unavailable(pending.request, "model_deadline_exceeded"), true);
                return;
            }
            exchange.completion().whenComplete((response, failure) -> {
                LanguageModelResult result;
                try {
                    // Without a reply the cost stays unknown; finish() marks that from the open exchange.
                    result = failure == null && response != null ? protocol.decode(pending.request, response)
                            : LanguageModelResult.unavailable(pending.request, "model_transport_failed");
                } catch (RuntimeException invalid) {
                    invalidReply(pending.request, invalid);
                    result = LanguageModelResult.unavailable(pending.request, "model_invalid_response")
                            .withUsage(ModelUsage.unknown());
                }
                finish(pending, result, false, failure == null && response != null);
            });
        } catch (RuntimeException failure) {
            finish(pending, LanguageModelResult.unavailable(pending.request, "model_transport_failed"), true);
        }
    }

    private void finish(Pending pending, LanguageModelResult result, boolean cancelTransport) {
        finish(pending, result, cancelTransport, false);
    }

    /** {@code answered} is true only for a result decoded from a reply the transport delivered. */
    private void finish(Pending pending, LanguageModelResult result, boolean cancelTransport, boolean answered) {
        String newFailure = null;
        synchronized (this) {
            if (pending.finished) {
                return;
            }
            long elapsed = monotonicClock.getAsLong() - pending.admittedAt;
            if (result != null) {
                // A reply that was read keeps its measured cost even when it arrives too late to use.
                ModelUsage usage = answered ? result.usage()
                        : pending.exchange != null ? ModelUsage.unknown() : ModelUsage.NONE;
                if (closed) {
                    result = LanguageModelResult.unavailable(pending.request, "model_closed");
                    cancelTransport = true;
                } else if (result.status() == LanguageModelResult.Status.COMPLETED
                        && elapsed >= limits.timeout().toNanos()) {
                    result = LanguageModelResult.unavailable(pending.request, "model_deadline_exceeded");
                }
                result = result.withUsage(usage.withElapsedMillis(TimeUnit.NANOSECONDS.toMillis(Math.max(0, elapsed))));
            }
            pending.finished = true;
            if (pending.deadline != null) {
                pending.deadline.cancel(false);
            }
            if (pending.dispatch != null) {
                pending.dispatch.cancel(false);
            }
            if (cancelTransport && pending.exchange != null) {
                try {
                    pending.exchange.cancel();
                } catch (RuntimeException ignored) {
                    // The outcome remains unavailable/cancelled; never retry uncertain remote work.
                }
            }
            if (active.remove(pending)) {
                if (pending.request.intent() == LanguageModelRequest.Intent.DIALOGUE) {
                    dialogueStreak = Math.min(3, dialogueStreak + 1);
                } else {
                    dialogueStreak = 0;
                }
            } else {
                queue(pending).remove(pending);
            }
            newFailure = noteOutcome(result);
            if (!closed && active.size() < limits.maxConcurrent()) {
                Pending next = next();
                if (next != null) {
                    active.add(next);
                    next.deadline.cancel(false);
                    long remaining = limits.timeout().toNanos() - (monotonicClock.getAsLong() - next.admittedAt);
                    next.deadline = scheduleDeadline(next, Math.max(0, remaining));
                    next.dispatch = scheduler.schedule(() -> dispatch(next), 0, TimeUnit.NANOSECONDS);
                }
            }
        }
        if (result != null) {
            pending.result.complete(result);
        }
        if (newFailure != null) {
            try {
                failureReporter.accept(newFailure);
            } catch (RuntimeException ignored) {
                // Diagnostics must never disturb admission or a completed result.
            }
        }
    }

    /** Notes how a request ended; returns a reason to report only when it differs from the last reported one. */
    private String noteOutcome(LanguageModelResult result) {
        if (result == null || closed) {
            return null;
        }
        if (result.status() == LanguageModelResult.Status.COMPLETED
                || LanguageModelResult.PREWARMED.equals(result.reason())) {
            reportedFailure = null; // A pre-warm that reached the provider ended as it should.
            answeredBefore = true;
            lastAnswerAt = monotonicClock.getAsLong();
            return null;
        }
        lastFailure = result.reason();
        lastFailureAt = monotonicClock.getAsLong();
        if (result.reason().equals(reportedFailure)) {
            return null;
        }
        reportedFailure = result.reason();
        return reportedFailure;
    }

    @Override
    public synchronized List<LanguageModelState> states() {
        long now = monotonicClock.getAsLong();
        return List.of(new LanguageModelState(active.size(), limits.maxConcurrent(), dialogue.size() + summaries.size(),
                limits.queueCapacity(), closed, lastFailure == null ? Optional.empty()
                        : Optional.of(new LanguageModelState.Failure(lastFailure, Duration.ofNanos(now - lastFailureAt))),
                answeredBefore ? Optional.of(Duration.ofNanos(now - lastAnswerAt)) : Optional.empty()));
    }

    private ArrayDeque<Pending> queue(Pending pending) {
        return pending.request.intent() == LanguageModelRequest.Intent.DIALOGUE ? dialogue : summaries;
    }

    private Pending next() {
        if (!summaries.isEmpty() && (dialogue.isEmpty() || dialogueStreak >= 3)) {
            return summaries.removeFirst();
        }
        return dialogue.isEmpty() ? summaries.pollFirst() : dialogue.removeFirst();
    }

    @Override
    public void close() {
        List<Pending> abandoned;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            abandoned = new ArrayList<>(dialogue);
            abandoned.addAll(summaries);
            abandoned.addAll(active);
        }
        try {
            for (Pending pending : abandoned) {
                finish(pending, LanguageModelResult.unavailable(pending.request, "model_closed"), true);
            }
        } finally {
            scheduler.shutdownNow();
            transport.close();
        }
    }

    private static CompletableFuture<LanguageModelResult> unavailable(LanguageModelRequest request, String reason) {
        return CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, reason));
    }

    /** One admission's immutable request and guarded transport/deadline ownership. */
    private static final class Pending {
        private final LanguageModelRequest request;
        private final long admittedAt;
        private final CompletableFuture<LanguageModelResult> result = new CompletableFuture<>();
        private ScheduledFuture<?> deadline;
        private ScheduledFuture<?> dispatch;
        private ChatTransport.Exchange exchange;
        private boolean finished;
        private boolean queued;

        private Pending(LanguageModelRequest request, long admittedAt) {
            this.request = request;
            this.admittedAt = admittedAt;
        }
    }

    /**
     * Names why a reply was rejected, for an operator: the request's intent, the exception type and the
     * decoder's own short reason with everything but letters, spaces and full stops removed, so no word
     * of the model's or a player's can reach the log through a parser's message.
     */
    private static void invalidReply(LanguageModelRequest request, RuntimeException invalid) {
        try {
            String message = invalid.getMessage() == null ? "" : invalid.getMessage();
            String reason = message.replaceAll("[^A-Za-z .]", "").strip();
            java.util.logging.Logger.getLogger("EpicAI-Minds.llm").info("[EpicAI-Minds] Model reply invalid: intent="
                    + request.intent() + " type=" + invalid.getClass().getSimpleName() + " reason="
                    + reason.substring(0, Math.min(60, reason.length())).replace(' ', '_'));
        } catch (RuntimeException ignored) {
            // A logger that fails must not change the request's outcome.
        }
    }
}
