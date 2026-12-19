package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.MemoryWriteResult;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Bounded observations of prolonged actual loud music, independent of dialogue/model generation.
 * Main-thread captures only; accepted writes retain the original incarnation and exact source on retry.
 * No lyrics, player names, learnt opinions, native hearing/sleep control or unasked provider request.
 */
public final class HeardMusicMemories implements AutoCloseable {
    static final int MAX_ACTORS = 64;
    static final int PER_POLL = 16;
    static final long HEARD_TICKS = 600;
    static final long MAX_GAP = 200;
    static final long REST_TICKS = 12_000;
    static final int PER_HOUR = 60;

    /** Bounded immutable projection of the one audible song, with no text identifying its owner. */
    public record Observation(UUID actor, UUID character, String title, String artist, String genre,
                              double loudness, Optional<UUID> owner) {
        public Observation {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(character, "character");
            Objects.requireNonNull(owner, "owner");
            title = words(title, 50);
            artist = words(artist, 30);
            genre = words(genre, 20);
            if (title.isBlank() || !(loudness >= 0.4 && loudness <= 1.0)) {
                throw new IllegalArgumentException("Only actually heard loud music is remembered.");
            }
        }
    }

    private static final class Listening {
        private final Observation observation;
        private final long first;
        private long last;
        private long restUntil;
        private ActorMemoryEntry pending;
        private boolean writing;
        private Listening(Observation observation, long now) {
            this.observation = observation;
            this.first = now;
            this.last = now;
        }
    }

    private final Supplier<List<UUID>> actors;
    private final Function<UUID, Optional<Observation>> hear;
    private final Function<ActorMemoryEntry, CompletableFuture<MemoryWriteResult>> write;
    private final Consumer<Runnable> dispatch;
    private final LongSupplier ticks;
    private final Clock clock;
    private final Consumer<String> log;
    private final Map<UUID, Listening> listening = new HashMap<>();
    private final Map<UUID, Long> resting = new HashMap<>();
    private int cursor;
    private long hour = Long.MIN_VALUE;
    private int writtenThisHour;
    private boolean closed;

    public HeardMusicMemories(Supplier<List<UUID>> actors, Function<UUID, Optional<Observation>> hear,
                              Function<ActorMemoryEntry, CompletableFuture<MemoryWriteResult>> write,
                              Consumer<Runnable> dispatch, LongSupplier ticks, Clock clock, Consumer<String> log) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.hear = Objects.requireNonNull(hear, "hear");
        this.write = Objects.requireNonNull(write, "write");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.ticks = Objects.requireNonNull(ticks, "ticks");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** One bounded server-thread pass, normally every40ticks. No caller-thread storage fallback. */
    public void poll() {
        if (closed) {
            return;
        }
        long now = ticks.getAsLong();
        List<UUID> roster = List.copyOf(actors.get()).stream().distinct().limit(MAX_ACTORS).toList();
        Set<UUID> current = new HashSet<>(roster);
        listening.keySet().retainAll(current);
        resting.entrySet().removeIf(entry -> entry.getValue() <= now);
        long currentHour = Math.floorDiv(now, 72_000);
        if (hour != currentHour) {
            hour = currentHour;
            writtenThisHour = 0;
        }
        if (roster.isEmpty()) {
            return;
        }
        for (int at = 0; at < Math.min(PER_POLL, roster.size()); at++) {
            UUID actor = roster.get((cursor + at) % roster.size());
            Optional<Observation> captured;
            try {
                captured = Objects.requireNonNull(hear.apply(actor), "observation");
            } catch (RuntimeException | LinkageError unavailable) {
                captured = Optional.empty();
            }
            if (captured.isEmpty() || !actor.equals(captured.orElseThrow().actor())) {
                listening.remove(actor);
                continue;
            }
            Observation observation = captured.orElseThrow();
            Listening state = listening.get(actor);
            if (state == null || !sameSong(state.observation, observation) || now < state.last
                    || (state.pending == null && now - state.last > MAX_GAP)) {
                state = new Listening(observation, now);
                listening.put(actor, state);
            }
            state.last = now;
            if (state.writing || now < state.restUntil || now < resting.getOrDefault(actor, Long.MIN_VALUE)
                    || writtenThisHour >= PER_HOUR || now - state.first < HEARD_TICKS) {
                continue;
            }
            if (state.pending == null) {
                state.pending = memory(observation);
            }
            Listening admitted = state;
            state.writing = true;
            writtenThisHour++;
            try {
                write.apply(state.pending).whenComplete((result, failure) -> {
                    try {
                        dispatch.accept(() -> completed(actor, admitted, result, failure));
                    } catch (RuntimeException stopped) {
                        // Accepted SQL finishes for its original incarnation; shutdown publishes nothing.
                    }
                });
            } catch (RuntimeException unavailable) {
                completed(actor, admitted, null, unavailable);
            }
        }
        cursor = (cursor + Math.min(PER_POLL, roster.size())) % roster.size();
    }

    private void completed(UUID actor, Listening state, MemoryWriteResult result, Throwable failure) {
        if (closed || listening.get(actor) != state) {
            return;
        }
        state.writing = false;
        if (failure != null || result == null || result == MemoryWriteResult.STALE_BINDING) {
            // Retry only the exact immutable source; a lost SQL acknowledgement is not a zero-cost success.
            state.restUntil = ticks.getAsLong() + 1_200;
            log.accept("Heard music memory: outcome=failed code=storage actor=" + actor);
            return;
        }
        resting.put(actor, ticks.getAsLong() + REST_TICKS);
        listening.remove(actor);
        log.accept("Heard music memory: outcome=" + (result == MemoryWriteResult.SOURCE_CONFLICT ? "refused" : "kept")
                + " actor=" + actor + " character=" + state.observation.character());
    }

    private ActorMemoryEntry memory(Observation observation) {
        var at = clock.instant();
        UUID source = UUID.nameUUIDFromBytes(("epicai-minds/heard-music/" + observation.character() + "/"
                + observation.owner() + "/" + observation.title() + "/" + at).getBytes(StandardCharsets.UTF_8));
        var feeling = MusicMemoryFeeling.observed(observation.character(), observation.genre());
        String summary = (observation.owner().isPresent() ? "A player played " : "I heard ")
                + MusicKnowledge.loudness(observation.loudness()) + " music near me: " + observation.title()
                + (observation.artist().isEmpty() ? "" : " by " + observation.artist())
                + (observation.genre().isEmpty() ? "" : " (" + observation.genre() + ")") + "." + feeling.words();
        return new ActorMemoryEntry(observation.actor(), observation.character(),
                new ActorMemorySource(source, ActorMemorySource.Kind.OBSERVED_EVENT, at), summary, at,
                observation.owner(), Optional.of(feeling.topic()), false, java.util.Optional.empty());
    }

    private static boolean sameSong(Observation first, Observation next) {
        return first.character().equals(next.character()) && first.title().equals(next.title())
                && first.artist().equals(next.artist()) && first.genre().equals(next.genre())
                && first.owner().equals(next.owner());
    }

    private static String words(String value, int maxCodePoints) {
        Objects.requireNonNull(value, "music text");
        StringBuilder plain = new StringBuilder();
        value.codePoints().filter(c -> !Character.isISOControl(c)
                && Character.getType(c) != Character.LINE_SEPARATOR && Character.getType(c) != Character.PARAGRAPH_SEPARATOR)
                .limit(maxCodePoints).forEach(plain::appendCodePoint);
        return plain.toString().strip();
    }

    @Override
    public void close() {
        closed = true;
        listening.clear();
        resting.clear();
    }
}
