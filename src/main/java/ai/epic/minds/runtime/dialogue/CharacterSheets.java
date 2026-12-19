package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/**
 * Sees that every character a player talks with gets its {@link PersonaSheet}: read from storage
 * if it has one, written by a model once if it has not.
 *
 * <p>{@link PlayerDialogueService} calls {@link #want} for the resident of each turn and
 * {@link #known} when it builds a prompt. Nothing waits for a sheet, so a sheet that is stored must
 * already be in memory by a talk's first line, or that line is made without the character's
 * persona and the next one changes the role text, which Claude's prompt cache then misses
 * (team-lead, 2026-11-15, after Ivy's first line on the test server went without hers). So at start
 * {@link #preload} reads the {@link #MAX_KNOWN} most recently written sheets into memory, off the
 * server thread, and {@link #prefetch} reads one character's stored sheet when a player who may
 * talk with it comes near ({@link FirstWords}). Neither asks a model or writes anything: a
 * character with no sheet yet still has one written only when a player talks with it, through
 * {@link #want}, going ahead on its traits alone meanwhile; later turns carry the sheet. A sheet belongs to the character id, so a replacement
 * resident is asked for afresh, and one that exists is never written again, here or in storage.
 *
 * <p>Writing is deliberately slow and bounded, because it spends money nobody asked for by
 * speaking: one sheet is in the making at a time, a new one starts no sooner than
 * {@link #WRITE_INTERVAL_MILLIS} after the last, and a character whose read or write failed, or
 * whose sheet the model got wrong, is left alone for {@link #RETRY_MILLIS}, twice as long after
 * each further failure in a row and never longer than {@link #MAX_RETRY_MILLIS}, so that one
 * resident whose sheet keeps failing costs a few requests a day at most; a kept sheet clears its
 * count. The request is made
 * outside the conversation (the supplied generator charges it to the actor and the server), so a
 * talk that ends does not waste it. At most {@link #MAX_KNOWN} sheets are held, least recently
 * used dropped first; a dropped one is read back from storage when next wanted.
 *
 * <p>Each sheet read, written or failed leaves one operator line through the supplied logger:
 * {@code Character sheet: outcome=<read|written|kept|failed> code=<detail> character=<uuid>
 * actor=<uuid>}, and the start's reading one: {@code Character sheets: outcome=<preloaded|failed>
 * count=<n>}. No line carries a word of a sheet. Calls are made on the server thread; storage
 * and provider results arrive on other threads and return through the supplied dispatcher before
 * any further request. State is guarded by this object's monitor.
 */
public final class CharacterSheets {
    /** Sheets held in memory at once. */
    static final int MAX_KNOWN = 512;
    /** Milliseconds between the starts of two sheet-writing requests: twelve a minute at most. */
    static final long WRITE_INTERVAL_MILLIS = 5_000;
    /** Milliseconds a character is left alone after its sheet could not be read, written or kept. */
    static final long RETRY_MILLIS = 600_000;
    /** The longest a character is left alone after failures in a row: a day. */
    static final long MAX_RETRY_MILLIS = 86_400_000;

    private final Function<UUID, CompletableFuture<Optional<PersonaSheet>>> load;
    private final IntFunction<CompletableFuture<Map<UUID, PersonaSheet>>> newest;
    private final BiFunction<UUID, PersonaSheet, CompletableFuture<Boolean>> save;
    private final Function<LanguageModelRequest, CompletableFuture<LanguageModelResult>> generate;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final LongSupplier clockMillis;
    private final Consumer<String> log;
    private final Map<UUID, PersonaSheet> known = new LinkedHashMap<>(64, 0.75f, true);
    private final Set<UUID> fetching = new HashSet<>();
    /** Characters a {@link #prefetch} found with no stored sheet, not read again until one is written. */
    private final Set<UUID> noneStored = new HashSet<>();
    private final Map<UUID, Long> leftAloneUntil = new HashMap<>();
    /** Failures in a row of each character left alone, which double its wait. */
    private final Map<UUID, Integer> failuresInARow = new HashMap<>();
    private UUID writing;
    private long lastWriteStarted = Long.MIN_VALUE / 2;

    /**
     * @param load reads a character's stored sheet off the server thread; empty when it has none
     * @param newest reads at most so many of the latest-written sheets off the server thread, newest first
     * @param save stores a character's sheet off the server thread; false when it already had one
     * @param generate submits a request outside any conversation and answers with its result
     * @param dispatchMain posts work to the server thread
     * @param clockMillis a millisecond clock, used only for the pacing and retry intervals
     * @param log receives one operator line for each sheet read, written, kept or failed
     */
    public CharacterSheets(Function<UUID, CompletableFuture<Optional<PersonaSheet>>> load,
                           IntFunction<CompletableFuture<Map<UUID, PersonaSheet>>> newest,
                           BiFunction<UUID, PersonaSheet, CompletableFuture<Boolean>> save,
                           Function<LanguageModelRequest, CompletableFuture<LanguageModelResult>> generate,
                           Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, LongSupplier clockMillis,
                           Consumer<String> log) {
        this.load = Objects.requireNonNull(load, "load");
        this.newest = Objects.requireNonNull(newest, "newest");
        this.save = Objects.requireNonNull(save, "save");
        this.generate = Objects.requireNonNull(generate, "generate");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** An owner that never reads or writes a sheet: characters speak from their traits alone. */
    public static CharacterSheets none() {
        return new CharacterSheets(character -> CompletableFuture.completedFuture(Optional.empty()),
                limit -> CompletableFuture.completedFuture(Map.of()), (character, sheet) -> CompletableFuture.completedFuture(false),
                request -> CompletableFuture.completedFuture(LanguageModelResult.unavailable(request, "disabled")),
                Runnable::run, () -> false, () -> 0L, line -> { });
    }

    /** The character's sheet, when it has been read or written since this owner started. */
    public synchronized Optional<PersonaSheet> known(UUID characterId) {
        return Optional.ofNullable(known.get(Objects.requireNonNull(characterId, "characterId")));
    }

    /**
     * Reads the most recently written stored sheets into memory, so that a character's first line
     * after start already carries its sheet. Server thread, once at start; returns at once, and a
     * sheet read or written meanwhile is kept over the one read here. A failure leaves each
     * character to be read when it is wanted, as before.
     */
    public void preload() {
        if (!serverThread.getAsBoolean()) {
            return;
        }
        CompletableFuture<Map<UUID, PersonaSheet>> read;
        try {
            read = Objects.requireNonNull(newest.apply(MAX_KNOWN), "newest");
        } catch (RuntimeException failure) {
            preloadLine("failed", 0);
            return;
        }
        read.whenComplete((stored, failure) -> {
            try {
                dispatchMain.accept(() -> preloaded(failure == null ? stored : null));
            } catch (RuntimeException refused) {
                // The plugin is stopping: characters are read when they are wanted.
            }
        });
    }

    private void preloaded(Map<UUID, PersonaSheet> stored) {
        if (stored == null) {
            preloadLine("failed", 0);
            return;
        }
        List<Map.Entry<UUID, PersonaSheet>> newestFirst = List.copyOf(stored.entrySet());
        int count = 0;
        synchronized (this) {
            // Oldest first, so the newest are the last dropped.
            for (Map.Entry<UUID, PersonaSheet> entry : newestFirst.reversed()) {
                if (known.size() < MAX_KNOWN && known.putIfAbsent(entry.getKey(), entry.getValue()) == null) {
                    count++;
                }
            }
        }
        preloadLine("preloaded", count);
    }

    /**
     * Asks for this resident's stored sheet to be read into memory before it is talked with, when a
     * player who may talk with it comes near. Never asks a model or writes: a character with no
     * stored sheet is remembered as having none, and gets one only through {@link #want}. Returns
     * at once; does nothing off the server thread or where {@link #want} would do nothing.
     */
    public void prefetch(VillagerMindContext resident) {
        fetch(resident, false);
    }

    /**
     * Asks for this resident's sheet to be on hand for later turns, written by a model when none is
     * stored. Returns at once; does nothing off the server thread, for a character whose sheet is
     * known or already being fetched, or for one left alone after a failure.
     */
    public void want(VillagerMindContext resident) {
        fetch(resident, true);
    }

    private void fetch(VillagerMindContext resident, boolean mayWrite) {
        Objects.requireNonNull(resident, "resident");
        UUID character = resident.characterId();
        synchronized (this) {
            if (!serverThread.getAsBoolean() || known.containsKey(character) || fetching.contains(character)
                    || leftAloneUntil.getOrDefault(character, Long.MIN_VALUE) > clockMillis.getAsLong()
                    || (!mayWrite && noneStored.contains(character))) {
                return;
            }
            fetching.add(character);
        }
        try {
            Objects.requireNonNull(load.apply(character), "load").whenComplete((stored, failure) -> post(() -> {
                if (failure != null || stored == null) {
                    fail(resident, "read_failed");
                } else if (stored.isPresent()) {
                    keep(resident, stored.orElseThrow(), "read", "stored");
                } else if (mayWrite) {
                    write(resident);
                } else {
                    none(character);
                }
            }, resident));
        } catch (RuntimeException failure) {
            fail(resident, "read_failed");
        }
    }

    /** Remembers that a character has no stored sheet, so that coming near it again reads nothing. */
    private void none(UUID character) {
        synchronized (this) {
            if (noneStored.size() >= MAX_KNOWN) {
                noneStored.clear();
            }
            noneStored.add(character);
        }
        release(character);
    }

    /** Asks a model for the sheet, unless another is being written or one was started too recently. */
    private void write(VillagerMindContext resident) {
        long now = clockMillis.getAsLong();
        synchronized (this) {
            if (writing != null || now - lastWriteStarted < WRITE_INTERVAL_MILLIS) {
                fetching.remove(resident.characterId()); // Not a failure: the next turn asks again.
                return;
            }
            writing = resident.characterId();
            lastWriteStarted = now;
        }
        try {
            Objects.requireNonNull(generate.apply(PersonaSheetPrompt.request(resident)), "generate")
                    .whenComplete((result, failure) -> post(() -> written(resident, result, failure), resident));
        } catch (RuntimeException failure) {
            fail(resident, "request_failed");
        }
    }

    private void written(VillagerMindContext resident, LanguageModelResult result, Throwable failure) {
        if (failure != null || result == null || result.status() != LanguageModelResult.Status.COMPLETED) {
            fail(resident, result == null || result.reason().isBlank() ? "request_failed" : code(result.reason()));
            return;
        }
        Optional<PersonaSheet> sheet = PersonaSheetPrompt.accepted(result.text());
        if (sheet.isEmpty()) {
            fail(resident, "sheet_refused");
            return;
        }
        try {
            Objects.requireNonNull(save.apply(resident.characterId(), sheet.orElseThrow()), "save")
                    .whenComplete((stored, error) -> post(() -> {
                        if (error != null || stored == null) {
                            fail(resident, "write_failed");
                        } else if (stored) {
                            keep(resident, sheet.orElseThrow(), "written", "stored");
                        } else {
                            // Another writer got there first; its sheet stands and is read at the next turn.
                            release(resident.characterId());
                            line("kept", "already_written", resident);
                        }
                    }, resident));
        } catch (RuntimeException error) {
            fail(resident, "write_failed");
        }
    }

    private void keep(VillagerMindContext resident, PersonaSheet sheet, String outcome, String code) {
        synchronized (this) {
            known.put(resident.characterId(), sheet);
            if (known.size() > MAX_KNOWN) {
                known.remove(known.keySet().iterator().next());
            }
            leftAloneUntil.remove(resident.characterId());
            failuresInARow.remove(resident.characterId());
            noneStored.remove(resident.characterId());
        }
        release(resident.characterId());
        line(outcome, code, resident);
    }

    private void fail(VillagerMindContext resident, String code) {
        synchronized (this) {
            if (leftAloneUntil.size() >= MAX_KNOWN) {
                leftAloneUntil.clear();
                failuresInARow.clear();
            }
            int failures = failuresInARow.merge(resident.characterId(), 1, Integer::sum);
            long wait = RETRY_MILLIS << Math.min(failures - 1, 20);
            leftAloneUntil.put(resident.characterId(), clockMillis.getAsLong() + Math.min(wait, MAX_RETRY_MILLIS));
        }
        release(resident.characterId());
        line("failed", code, resident);
    }

    private synchronized void release(UUID character) {
        fetching.remove(character);
        if (character.equals(writing)) {
            writing = null;
        }
    }

    /** Runs a continuation on the server thread; a refused post leaves the character to be asked for again. */
    private void post(Runnable continuation, VillagerMindContext resident) {
        try {
            dispatchMain.accept(continuation);
        } catch (RuntimeException refused) {
            release(resident.characterId());
        }
    }

    private void preloadLine(String outcome, int count) {
        try {
            log.accept("Character sheets: outcome=" + outcome + " count=" + count);
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a character knows of itself.
        }
    }

    private void line(String outcome, String code, VillagerMindContext resident) {
        try {
            log.accept("Character sheet: outcome=" + outcome + " code=" + code + " character=" + resident.characterId()
                    + " actor=" + resident.actorId());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a character knows of itself.
        }
    }

    /** A provider or spend reason as one bounded lowercase word. */
    private static String code(String reason) {
        String word = reason.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        return word.length() > 48 ? word.substring(0, 48) : word;
    }
}
