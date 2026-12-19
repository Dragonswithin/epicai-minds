package ai.epic.minds.runtime.chat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/** Bounded main-thread display state for explicitly captured listeners; guards revalidate the exact source and hearing. */
public final class OverheardCaptions implements AutoCloseable {
    static final int MAX_PLAYERS = 256, MAX_SOURCES = 8, MAX_LINE_CHARACTERS = 2048;
    static final long MAX_AGE_TICKS = 1800;
    private final Map<UUID, LinkedHashMap<UUID, Caption>> waiting = new HashMap<>();
    private final Map<UUID, UUID> playing = new HashMap<>();
    private final LongSupplier ticks;
    private final BooleanSupplier serverThread;
    private final BiConsumer<UUID, String> show;
    private final int width, minimumTicks, charactersPerSecond;
    private long lastTick = Long.MIN_VALUE;
    private boolean closed;
    private long revision;

    public OverheardCaptions(LongSupplier ticks, BooleanSupplier serverThread, BiConsumer<UUID, String> show,
                             MindsChatPresentation settings) {
        this.ticks = Objects.requireNonNull(ticks); this.serverThread = Objects.requireNonNull(serverThread);
        this.show = Objects.requireNonNull(show); Objects.requireNonNull(settings);
        width = settings.captionCharacters(); minimumTicks = settings.captionMinTicks();
        charactersPerSecond = settings.captionCharactersPerSecond();
    }

    /** Offers only this listener, never a radius search. Negative/nonfinite distance revokes the captured delivery. */
    public boolean offer(UUID listener, UUID source, String line, DoubleSupplier currentDistance) {
        Objects.requireNonNull(listener); Objects.requireNonNull(source); Objects.requireNonNull(line);
        Objects.requireNonNull(currentDistance);
        if (closed || !serverThread.getAsBoolean() || line.isBlank() || line.length() > MAX_LINE_CHARACTERS) { return false; }
        long before = revision;
        double initialDistance = distance(currentDistance);
        if (closed || revision != before || !valid(initialDistance)) { return false; }
        if (!waiting.containsKey(listener) && waiting.size() >= MAX_PLAYERS) { return false; }
        var sources = waiting.computeIfAbsent(listener, ignored -> new LinkedHashMap<>());
        if (!sources.containsKey(source) && sources.size() >= MAX_SOURCES) { return false; }
        Caption next = new Caption(split(line, width), currentDistance, ticks.getAsLong() + MAX_AGE_TICKS);
        Caption previous = sources.get(source);
        if (previous != null && previous.shown && !previous.finished) {
            previous.pending = next; // One bounded latest unread line; never replace a readable current page.
        } else {
            sources.put(source, next);
        }
        revision++;
        return true;
    }

    /** Revalidates every queued source before selecting the nearest; refreshes only an action bar, never chat. */
    public void tick() {
        if (closed || !serverThread.getAsBoolean()) { return; }
        long now = ticks.getAsLong();
        if (now < lastTick) { clearAll(); }
        lastTick = now;
        long version = revision;
        for (UUID listener : List.copyOf(waiting.keySet())) {
            if (closed) { return; }
            var sources = waiting.get(listener);
            if (sources == null) { continue; }
            Caption nearest = null; UUID selected = null; double best = Double.POSITIVE_INFINITY;
            Iterator<Map.Entry<UUID, Caption>> iterator = sources.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next(); Caption caption = entry.getValue();
                double distance = distance(caption.distance);
                if (closed || version != revision) { return; }
                if (!valid(distance) || now >= caption.expiresAt) { iterator.remove(); continue; }
                if (entry.getKey().equals(playing.get(listener)) && now >= caption.until && caption.shown) {
                    caption.page++; caption.shown = false;
                    if (caption.page >= caption.pages.size()) {
                        if (caption.pending == null) { iterator.remove(); continue; }
                        caption = caption.pending;
                        entry.setValue(caption);
                        distance = distance(caption.distance);
                        if (closed || version != revision) { return; }
                        if (!valid(distance) || now >= caption.expiresAt) { iterator.remove(); continue; }
                    }
                }
                if (distance < best) { best = distance; nearest = caption; selected = entry.getKey(); }
            }
            if (nearest == null) { clear(listener); continue; }
            if (!selected.equals(playing.get(listener)) || !nearest.shown) {
                String page = nearest.pages.get(nearest.page);
                nearest.until = now + Math.max(minimumTicks,
                        (long) Math.ceil(page.codePointCount(0, page.length()) * 20.0 / charactersPerSecond));
                nearest.shown = true;
                playing.put(listener, selected);
            }
            deliver(listener, nearest.pages.get(nearest.page));
            if (closed || version != revision) { return; }
        }
    }

    /** Natural speech completion drains already accepted pages under their original guards and expiry. */
    public void endSource(UUID source) {
        if (closed || !serverThread.getAsBoolean()) { return; }
        revision++;
        for (var sources : waiting.values()) {
            Caption caption = sources.get(source);
            if (caption != null) {
                caption.finished = true;
                if (caption.pending != null) { caption.pending.finished = true; }
            }
        }
    }

    /** Abort/replacement closes only this source immediately; no late or remaining pages survive. */
    public void closeSource(UUID source) {
        if (closed || !serverThread.getAsBoolean()) { return; }
        revision++;
        for (UUID listener : List.copyOf(waiting.keySet())) {
            var sources = waiting.get(listener);
            if (sources == null) { continue; }
            sources.remove(source);
            if (source.equals(playing.get(listener))) {
                playing.remove(listener);
                deliver(listener, "");
            }
            if (sources.isEmpty()) { waiting.remove(listener); }
        }
    }

    private void clear(UUID listener) {
        waiting.remove(listener);
        if (playing.remove(listener) != null) { deliver(listener, ""); }
    }

    private void clearAll() { for (UUID listener : List.copyOf(waiting.keySet())) { clear(listener); } }

    private void deliver(UUID player, String line) {
        try { show.accept(player, line); } catch (RuntimeException | LinkageError unavailable) { clearSilently(player); }
    }

    private void clearSilently(UUID player) { waiting.remove(player); playing.remove(player); }
    private static double distance(DoubleSupplier guard) {
        try { return guard.getAsDouble(); } catch (RuntimeException | LinkageError unavailable) { return Double.NaN; }
    }
    private static boolean valid(double value) { return Double.isFinite(value) && value >= 0; }

    /** Splits display pages at words where possible, without breaking a Unicode code point or changing stored text. */
    static List<String> split(String line, int width) {
        List<String> pages = new ArrayList<>();
        int start = 0;
        while (start < line.length()) {
            int end = line.offsetByCodePoints(start, Math.min(width, line.codePointCount(start, line.length())));
            if (end < line.length()) {
                int space = line.lastIndexOf(' ', end - 1);
                if (space > start) { end = space + 1; }
            }
            String page = line.substring(start, end).strip();
            if (!page.isBlank()) { pages.add(page); }
            start = end;
        }
        return List.copyOf(pages);
    }

    @Override public void close() {
        if (closed) { return; }
        closed = true; revision++;
        if (serverThread.getAsBoolean()) { clearAll(); } else { waiting.clear(); playing.clear(); }
    }

    private static final class Caption {
        final List<String> pages; final DoubleSupplier distance; final long expiresAt;
        int page; long until; boolean shown, finished; Caption pending;
        Caption(List<String> pages, DoubleSupplier distance, long expiresAt) {
            this.pages = pages; this.distance = distance; this.expiresAt = expiresAt;
        }
    }
}
