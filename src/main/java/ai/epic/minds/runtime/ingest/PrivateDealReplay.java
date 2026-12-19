package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.IngestionCursorStore.Gap;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.PlayerDealRecord;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Reads one bounded page of Villagers' private completed gift or merchant receipts on the server thread. The SQL
 * lane commits the original parties, time, and delivered items before the page cursor.
 * A crash between those writes replays the same operation IDs. Duplicate writes are acknowledged;
 * conflicting goods, unconfirmed worlds, unexplained sequence holes and failed reads or writes leave
 * the cursor in place. Explicit source gaps and their page cursor are recorded in one transaction.
 * Call {@link #close} on the server thread before storage shuts down. Reopening resumes the durable
 * cursor without needing the giver online or a currently loaded recipient body.
 */
public final class PrivateDealReplay implements AutoCloseable {
    /** Each private owner stream has an independent source identity and durable checkpoint. */
    public enum Ledger {
        GIFTS("villagers-accepted-gifts-v1"), MERCHANTS("villagers-settled-merchants-v1");
        final String consumer;
        Ledger(String consumer) { this.consumer = consumer; }
    }
    public static final int PAGE_SIZE = 16;

    /** Server-thread read of a private owner page. Absence means the service cannot confirm the page. */
    public interface Source {
        Optional<Page> after(Optional<IngestionCursor> cursor, int limit);
    }

    /** Holder-private gift feed. The 6.7 view also includes agreed ground gifts older readers could skip. */
    public interface Gifts extends Source {
        /** Whether this feed includes both native window and agreed ground gifts. */
        default boolean includesGroundGifts() { return false; }
    }
    /** Registry key for Villagers' private settled native-result ledger. */
    public interface Merchants extends Source {}

    /** Private accounting projection for an original completed operation, including the resident's original world. */
    public record Entry(UUID world, PlayerDealRecord deal) {
        public Entry { Objects.requireNonNull(world); Objects.requireNonNull(deal); }
    }

    /** The source's high-water cursor for this page and its ordered accepted operations. */
    public record Page(IngestionCursor next, List<Entry> entries, Set<String> gaps) {
        public Page {
            Objects.requireNonNull(next);
            entries = List.copyOf(entries);
            gaps = Set.copyOf(gaps);
            var operations = new HashSet<UUID>();
            for (Entry entry : entries) {
                if (!operations.add(entry.deal().transactionId())) {
                    throw new IllegalArgumentException("Duplicate operation in page.");
                }
            }
            if (entries.size() > PAGE_SIZE) {
                throw new IllegalArgumentException("Too many gift or merchant receipts in one page.");
            }
        }
    }

    private final Ledger ledger;
    private final String consumer;
    private final Source source;
    private final ObservedMemoryPort memory;
    private final Predicate<UUID> currentWorld;
    private final Consumer<Runnable> onMain;
    private final BooleanSupplier serverThread;
    private final Consumer<String> log;
    private Optional<IngestionCursor> cursor = Optional.empty();
    private boolean loaded;
    private boolean busy;
    private boolean closed;
    private String problem;
    private Set<Gap> savedGaps = Set.of();

    public PrivateDealReplay(Ledger ledger, Source source, ObservedMemoryPort memory, Predicate<UUID> currentWorld,
                              Consumer<Runnable> onMain, BooleanSupplier serverThread, Consumer<String> log) {
        this.ledger = Objects.requireNonNull(ledger);
        // Old windows keep their original physical operation IDs when reread in the expanded view.
        this.consumer = ledger == Ledger.GIFTS && source instanceof Gifts gifts && gifts.includesGroundGifts()
                ? "villagers-accepted-gifts-v2" : ledger.consumer;
        this.source = Objects.requireNonNull(source);
        this.memory = Objects.requireNonNull(memory);
        this.currentWorld = Objects.requireNonNull(currentWorld);
        this.onMain = Objects.requireNonNull(onMain);
        this.serverThread = Objects.requireNonNull(serverThread);
        this.log = Objects.requireNonNull(log);
    }

    /** Admits at most one page on the server thread, with no overlapping reads while its write is pending. */
    public void poll() {
        if (closed || busy || !serverThread.getAsBoolean()) {
            return;
        }
        try {
            if (!loaded) {
                busy = true;
                memory.loadCursor(consumer).whenComplete((saved, failure) -> onMain.accept(() -> {
                    busy = false;
                    if (!closed && failure == null && saved != null) {
                        cursor = saved;
                        loaded = true;
                    } else if (!closed) {
                        problem("cursor_read");
                    }
                }));
                return;
            }
            var result = source.after(cursor, PAGE_SIZE);
            if (result.isEmpty()) {
                problem("unavailable");
                return;
            }
            Page page = result.orElseThrow();
            boolean replacement = cursor.filter(saved -> !saved.runId().equals(page.next().runId())).isPresent();
            if (replacement && !page.gaps().contains("SOURCE_REPLACED")) {
                problem("unreported_source_change");
                return;
            }
            long previous = replacement ? 0 : cursor.map(IngestionCursor::sequence).orElse(0L);
            if (page.next().sequence() < previous || page.next().sequence() - previous < page.entries().size()) {
                problem("cursor_order");
                return;
            }
            if (page.gaps().isEmpty() && page.next().sequence() - previous != page.entries().size()) {
                problem("unreported_history_gap");
                return;
            }
            Set<Gap> gaps = page.gaps().stream().map(Gap::valueOf).collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (cursor.filter(page.next()::equals).isPresent() && savedGaps.containsAll(gaps)) {
                return;
            }
            if (page.entries().stream().map(Entry::deal).anyMatch(deal ->
                    deal.got().isEmpty() || (ledger == Ledger.GIFTS) != deal.gave().isEmpty())) {
                problem("wrong_receipt_kind");
                return;
            }
            if (page.entries().stream().anyMatch(entry -> !currentWorld.test(entry.world()))) {
                problem("world_unconfirmed");
                return;
            }
            busy = true;
            var writes = CompletableFuture.<Void>completedFuture(null);
            for (Entry entry : page.entries()) {
                writes = writes.thenCompose(done -> memory.rememberDeal(entry.deal()).thenAccept(outcome -> {
                    if (outcome != MemoryWriteResult.ACCEPTED && outcome != MemoryWriteResult.DUPLICATE) {
                        throw new IllegalStateException("Receipt could not be acknowledged.");
                    }
                }));
            }
            writes.thenCompose(done -> gaps.isEmpty() ? memory.saveCursor(consumer, page.next())
                    : memory.saveCursorWithGaps(consumer, page.next(), gaps)).whenComplete((done, failure) ->
                    onMain.accept(() -> {
                        busy = false;
                        if (!closed && failure == null) {
                            boolean samePage = cursor.filter(page.next()::equals).isPresent();
                            if (!gaps.isEmpty() && (!samePage || !savedGaps.containsAll(gaps))) {
                                log.accept("Private " + ledger + " history coverage recorded: " + page.next() + " " + gaps);
                            }
                            var observed = new HashSet<>(gaps);
                            if (samePage) { observed.addAll(savedGaps); }
                            savedGaps = Set.copyOf(observed);
                            cursor = Optional.of(page.next());
                            problem = null;
                        } else if (!closed) {
                            problem("receipt_or_cursor_write");
                        }
                    }));
        } catch (RuntimeException | LinkageError unavailable) {
            busy = false;
            problem("owner_or_storage_unavailable");
        }
    }

    private void problem(String code) {
        if (!code.equals(problem)) {
            problem = code;
            log.accept("Private " + ledger + " receipt replay: " + code);
        }
    }

    @Override public void close() { closed = true; }
}
