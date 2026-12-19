package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.VillageHistoryEvent;
import ai.epic.minds.memory.VillageHistoryStore;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Minds' archive-before-projection lifecycle. One bounded page; all recipients precede the source cursor.
 * Pending accepted facts survive producer absence/restart. Current uncertainty and unknown historical
 * recipients pause; historic loss is durably disclosed while later individually confirmed facts continue.
 */
public final class VillageHistoryReplay implements AutoCloseable {
    public static final String CONSUMER = "villagers-village-history-v1";
    private final Supplier<Optional<VillageReplayPort>> ports;
    private final VillageHistoryStore history;
    private final DurableActorMemory worker;
    private final ObservedMemoryPort storage;
    private final VillageEventMemories memories;
    private final Consumer<Runnable> dispatch;
    private final BooleanSupplier serverThread;
    private final Predicate<UUID> currentWorld;
    private final Consumer<String> log;
    private Optional<IngestionCursor> cursor = Optional.empty();
    private UUID observedSource;
    private boolean loaded;
    private boolean busy;
    private boolean closed;
    private String lastProblem;

    public VillageHistoryReplay(Supplier<Optional<VillageReplayPort>> ports, VillageHistoryStore history,
                                DurableActorMemory worker, ObservedMemoryPort storage, Consumer<Runnable> dispatch,
                                BooleanSupplier serverThread, Predicate<UUID> currentWorld, Consumer<String> log) {
        this.ports = Objects.requireNonNull(ports); this.history = Objects.requireNonNull(history);
        this.worker = Objects.requireNonNull(worker); this.storage = Objects.requireNonNull(storage);
        this.dispatch = Objects.requireNonNull(dispatch); this.serverThread = Objects.requireNonNull(serverThread);
        this.currentWorld = Objects.requireNonNull(currentWorld); this.log = Objects.requireNonNull(log);
        memories = new VillageEventMemories(storage, log);
    }

    public void poll() {
        if (closed || busy || !serverThread.getAsBoolean()) return;
        busy = true;
        if (!loaded) {
            safe(() -> storage.loadCursor(CONSUMER)).whenComplete((saved, failed) -> onMain(() -> {
                busy = false;
                if (failed != null || saved == null) { problem("cursor_unavailable"); return; }
                cursor = saved; observedSource = saved.map(IngestionCursor::runId).orElse(observedSource); loaded = true;
            }));
        } else {
            safe(() -> worker.runOnStorage(() -> history.pending(VillageReplayPort.PAGE_SIZE)))
                    .whenComplete((pending, failure) -> onMain(() -> {
                        if (failure != null || pending == null) { busy = false; problem("archive_unavailable"); return; }
                        if (!pending.isEmpty()) {
                            project(pending).whenComplete((ignored, failed) -> onMain(() -> {
                                busy = false;
                                if (failed != null) problem("archived_projection_unacknowledged");
                            }));
                        } else readPage();
                    }));
        }
    }

    private void readPage() {
        VillageReplayPort owner;
        VillageReplayPort.Page page;
        try {
            owner = ports.get().orElseThrow();
            page = owner.replay(cursor, VillageReplayPort.PAGE_SIZE).orElseThrow();
        } catch (RuntimeException | LinkageError unavailable) { busy = false; problem("publication_unavailable"); return; }
        long after = cursor.map(IngestionCursor::sequence).orElse(0L);
        if (page.gaps().contains(VillageReplayPort.Gap.SOURCE_REPLACED)
                || (observedSource != null && !observedSource.equals(page.sourceId()))
                || after > page.head() || page.next().sequence() < after
                || page.events().stream().anyMatch(event -> event.sequence() <= after)
                || (after < page.oldest() - 1 && page.gaps().isEmpty())) {
            busy = false; problem("publication_source_or_boundary_mismatch"); return;
        }
        if (page.gaps().isEmpty()) {
            long previous = after;
            for (var event : page.events()) {
                if (event.sequence() != previous + 1) { busy = false; problem("unreported_publication_gap"); return; }
                previous = event.sequence();
            }
            if (previous != page.next().sequence()) { busy = false; problem("unreported_publication_gap"); return; }
        }
        if (page.events().stream().anyMatch(event -> !world(event.worldId()))) {
            busy = false; problem("historical_world_unconfirmed"); return;
        }
        observedSource = page.sourceId();
        Set<VillageHistoryStore.Gap> gaps = page.gaps().stream().map(gap -> VillageHistoryStore.Gap.valueOf(gap.name()))
                .collect(Collectors.toUnmodifiableSet());
        safe(() -> worker.runOnStorage(() -> {
            history.archive(page.sourceId(), page.next().sequence(), page.events(), gaps); return null;
        })).whenComplete((archived, archiveFailure) -> onMain(() -> {
            if (archiveFailure != null) { busy = false; problem("archive_write_unacknowledged"); return; }
            project(page.events()).whenComplete((ignored, projectionFailure) -> onMain(() -> {
                if (projectionFailure != null) { busy = false; problem("recipient_projection_unacknowledged"); return; }
                try {
                    if (ports.get().filter(current -> current == owner).isEmpty()) throw new IllegalStateException();
                } catch (RuntimeException | LinkageError changed) {
                    busy = false; problem("publisher_changed_before_cursor"); return;
                }
                if (cursor.filter(page.next()::equals).isPresent()) { busy = false; return; }
                safe(() -> storage.saveCursor(CONSUMER, page.next())).whenComplete((saved, failed) -> onMain(() -> {
                    busy = false;
                    if (failed != null) { loaded = false; problem("cursor_write_unacknowledged"); }
                    else {
                        cursor = Optional.of(page.next()); lastProblem = null;
                        write("Village history: acknowledged=" + page.sourceId() + ":" + page.next().sequence()
                                + " records=" + page.events().size() + " historical_gaps=" + gaps);
                    }
                }));
            }));
        }));
    }

    private CompletableFuture<Void> project(List<VillageHistoryEvent> events) {
        CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
        for (var event : events) {
            if (!world(event.worldId()) || !event.projectionKnown()) {
                return done.thenCompose(ignored -> CompletableFuture.failedFuture(
                        new IllegalStateException("Historical world/recipient/subject evidence is unknown.")));
            }
            done = done.thenCompose(ignored -> event.memory().map(memory -> memories.happened(
                    new VillageLifePort.Happening(VillageHistoryEvent.identity(event.sourceId(), event.eventId()),
                            VillageLifePort.Kind.valueOf(memory.kind()), event.villageKey(), memory.subject(),
                            memory.subjectName(), Optional.empty(), memory.cause(), memory.raid(), event.occurredAt(),
                            memory.witnesses().stream().map(member -> new VillageLifePort.Witness(
                                    member.actorId(), member.characterId())).toList())))
                    .orElseGet(() -> CompletableFuture.completedFuture(null)))
                    .thenCompose(ignored -> worker.runOnStorage(() -> { history.projected(event); return null; }));
        }
        return done;
    }

    private boolean world(UUID id) {
        try { return currentWorld.test(id); }
        catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private void onMain(Runnable work) {
        try { dispatch.accept(() -> {
            if (closed || !serverThread.getAsBoolean()) return;
            try { work.run(); }
            catch (RuntimeException | LinkageError failed) { busy = false; loaded = false; problem("callback_unavailable"); }
        }); } catch (RuntimeException stopped) { /* No cursor acknowledgement after scheduler shutdown. */ }
    }
    private static <T> CompletableFuture<T> safe(Supplier<CompletableFuture<T>> action) {
        try { return Objects.requireNonNull(action.get()); }
        catch (RuntimeException failed) { return CompletableFuture.failedFuture(failed); }
    }
    private void problem(String code) {
        if (!Objects.equals(lastProblem, code)) { lastProblem = code; write("Village history: code=" + code); }
    }
    private void write(String message) {
        try { log.accept(message); } catch (RuntimeException ignored) { /* Logging cannot acknowledge data. */ }
    }
    @Override public void close() { closed = true; }
}
