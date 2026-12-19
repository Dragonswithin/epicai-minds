package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.IngestionCursor;
import java.util.List;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.Predicate;
import java.util.UUID;

/** One bounded resident-history page at a time; durable all-recipient acknowledgement precedes its cursor. */
public final class ResidentLifeReplay implements AutoCloseable {
    public static final String CONSUMER = "villagers-resident-history-v1";
    private static final int MEMORY_BUDGET = 64;
    private final Supplier<Optional<ResidentReplayPort>> ports;
    private final ObservedMemoryPort storage;
    private final VillageEventMemories memories;
    private final Consumer<Runnable> dispatch;
    private final BooleanSupplier serverThread;
    private final Predicate<UUID> currentWorld;
    private UUID observedSource;
    private final Consumer<String> log;
    private Optional<IngestionCursor> cursor = Optional.empty();
    private boolean loaded;
    private boolean busy;
    private boolean closed;
    private String lastProblem;
    private String lastGap;

    public ResidentLifeReplay(Supplier<Optional<ResidentReplayPort>> ports, ObservedMemoryPort storage,
                              Consumer<Runnable> dispatch, BooleanSupplier serverThread, Predicate<UUID> currentWorld, Consumer<String> log) {
        this.ports = Objects.requireNonNull(ports, "ports");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.currentWorld = Objects.requireNonNull(currentWorld, "currentWorld");
        this.log = Objects.requireNonNull(log, "log");
        this.memories = new VillageEventMemories(storage, log);
    }

    /** Server thread only. Unavailable ownership/history never becomes an empty successful read. */
    public void poll() {
        if (closed || busy || !serverThread.getAsBoolean()) return;
        if (!loaded) {
            busy = true;
            future(() -> storage.loadCursor(CONSUMER)).whenComplete((saved, failure) -> onMain(() -> {
                busy = false;
                if (failure != null || saved == null) { problem("cursor_unavailable"); return; }
                cursor = saved;
                if (observedSource == null) observedSource = saved.map(IngestionCursor::runId).orElse(null);
                loaded = true;
            }));
            return;
        }
        Optional<ResidentReplayPort> found;
        Optional<ResidentReplayPort.Page> read;
        try {
            found = ports.get();
            if (found.isEmpty()) { problem("service_unavailable"); return; }
            read = found.orElseThrow().replay(cursor, ResidentReplayPort.PAGE_SIZE);
        } catch (RuntimeException | LinkageError failure) { problem("history_unavailable"); return; }
        if (read == null || read.isEmpty()) { problem("history_unavailable"); return; }
        ResidentReplayPort.Page page = read.orElseThrow();
        long after = cursor.map(IngestionCursor::sequence).orElse(0L);
        if (page.gaps().contains(ResidentReplayPort.Gap.SOURCE_REPLACED)
                || (observedSource != null && !observedSource.equals(page.sourceId()))
                || cursor.filter(old -> !old.runId().equals(page.sourceId())).isPresent()) {
            problem("source_replaced"); return;
        }
        if (after > page.head() || page.next().sequence() < after
                || page.entries().stream().anyMatch(entry -> entry.sequence() <= after)
                || (after < page.oldest() - 1 && page.gaps().isEmpty())) {
            problem("invalid_history_boundary"); return;
        }
        observedSource = page.sourceId();
        if (page.gaps().isEmpty()) {
            long previous = after;
            for (ResidentReplayPort.Entry entry : page.entries()) {
                if (entry.sequence() - 1 != previous) { problem("unreported_history_gap"); return; }
                previous = entry.sequence();
            }
            if (page.next().sequence() != previous) { problem("unreported_history_gap"); return; }
        }
        if (!page.gaps().isEmpty()) {
            // Existing ingestion policy: declare lost history, remember only retained confirmed facts.
            String gap = page.sourceId() + ":" + page.gaps().stream().map(Enum::name).sorted().toList();
            if (!gap.equals(lastGap)) {
                write("Resident history: code=historical_gap_confirmed_only source=" + gap);
                lastGap = gap;
            }
        }
        List<ResidentReplayPort.Entry> selected = new ArrayList<>();
        int count = 0;
        boolean truncated = false;
        for (ResidentReplayPort.Entry entry : page.entries()) {
            boolean world;
            try { world = currentWorld.test(entry.worldId()); }
            catch (RuntimeException | LinkageError unavailable) { world = false; }
            if (!world) { problem("historical_world_unconfirmed"); truncated = true; break; }
            if (!entry.knownMembers()) { problem("historical_membership_unknown"); truncated = true; break; }
            int witnesses = entry.memory().map(happening -> happening.witnesses().size()).orElse(0);
            if (!selected.isEmpty() && count + witnesses > MEMORY_BUDGET) { truncated = true; break; }
            selected.add(entry);
            count += witnesses;
        }
        if (truncated && selected.isEmpty()) return;
        IngestionCursor through = truncated
                ? new IngestionCursor(page.sourceId(), selected.getLast().sequence()) : page.next();
        if (cursor.filter(through::equals).isPresent()) return;
        busy = true;
        CompletableFuture<Void> acknowledged = CompletableFuture.completedFuture(null);
        for (ResidentReplayPort.Entry entry : selected) {
            if (entry.memory().isPresent()) {
                acknowledged = acknowledged.thenCompose(ignored -> memories.happened(entry.memory().orElseThrow()));
            }
        }
        ResidentReplayPort owner = found.orElseThrow();
        acknowledged.whenComplete((ignored, failure) -> onMain(() -> {
            if (failure != null) { busy = false; problem("recipient_write_unacknowledged"); return; }
            if (!sameOwner(owner)) {
                busy = false; problem("service_changed_before_cursor"); return;
            }
            future(() -> storage.saveCursor(CONSUMER, through)).whenComplete((saved, saveFailure) -> onMain(() -> {
                busy = false;
                if (saveFailure != null) {
                    loaded = false; // Lost acknowledgement may already have committed: reload, never invent a new position.
                    problem("cursor_write_unacknowledged");
                } else {
                    cursor = Optional.of(through);
                    lastProblem = null;
                    write("Resident history: acknowledged=" + through.runId() + ":" + through.sequence()
                            + " records=" + selected.size());
                }
            }));
        }));
    }

    private boolean sameOwner(ResidentReplayPort owner) {
        try { return ports.get().filter(current -> current == owner).isPresent(); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    private static <T> CompletableFuture<T> future(Supplier<CompletableFuture<T>> operation) {
        try { return Objects.requireNonNull(operation.get(), "storage future"); }
        catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    private void onMain(Runnable work) {
        try { dispatch.accept(() -> {
            if (closed || !serverThread.getAsBoolean()) return;
            try { work.run(); }
            catch (RuntimeException | LinkageError failure) {
                busy = false;
                loaded = false;
                problem("callback_unavailable");
            }
        }); }
        catch (RuntimeException refused) { /* A stopped scheduler acknowledges no cursor. */ }
    }

    private void problem(String code) {
        if (Objects.equals(lastProblem, code)) return;
        lastProblem = code;
        write("Resident history: code=" + code);
    }

    private void write(String line) {
        try { log.accept(line); }
        catch (RuntimeException ignored) { /* Logging cannot acknowledge history. */ }
    }

    /** SQL already running drains with its owner; no new page/cursor is admitted after close. */
    @Override public void close() { closed = true; }
}
