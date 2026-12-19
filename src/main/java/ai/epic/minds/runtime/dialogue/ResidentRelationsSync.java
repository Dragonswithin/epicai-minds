package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import java.util.ArrayList;
import java.time.Instant;
import java.util.function.BiFunction;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Keeps Villagers told of each resident's relations: its friends and pastimes, as
 * {@link ResidentRelations} works them out from what it remembers (roadmap item 22, part C).
 *
 * <p>With {@code personas.sync-relations} on, the plugin calls {@link #sync} on the server thread
 * every few minutes. A pass takes the next {@link #PER_PASS} residents of the behavior owner's
 * roster ({@link ResidentRelationsPort#residents}), round the roster in turn, recalls each one's
 * memories on the storage worker, and back on the server thread works out its relations and hands
 * over its friends and pastimes when they differ from what this plugin last handed over for it.
 * Friends, and the residents it likes or avoids (Villagers API 3.8), are only residents on the
 * roster and never the character itself; a hand-over refused for a resident it names
 * ({@code friend_not_found}, {@code friend_is_self}, {@code standing_is_self},
 * {@code friend_disliked}) is tried once more naming no resident, so the pastimes and its standing
 * toward players still go. Only one pass runs at a time; one that has not finished when
 * the next is due is not overlapped. No model is called: the regards it reads were written by the
 * memory requests already made, and everything else is code.
 *
 * <p>What was handed over is kept in memory only, so after a restart every resident is handed over
 * once more, which replaces each set with the same values. A pass that wrote, was refused or failed
 * leaves one operator line, {@code Resident relations: written=<n> unchanged=<n> refused=<n>
 * failed=<n> codes=<code,...|none>}, with no character's relations in it; a pass that changed
 * nothing leaves none. A resident's own line of what it now holds is written for each one handed
 * over: {@code Resident relations set: character=<uuid> friends=<n> liked=<n> disliked=<n>
 * pastimes=<pastime,...>}.
 */
public final class ResidentRelationsSync {
    /** Residents considered in one pass. */
    static final int PER_PASS = 8;
    private static final Set<String> FRIEND_REFUSALS = Set.of("friend_not_found", "friend_is_self", "standing_is_self",
            "friend_disliked");

    private final Supplier<Optional<ResidentRelationsPort>> port;
    private final Function<UUID, CompletableFuture<List<ActorMemoryEntry>>> recall;
    private final BiFunction<UUID, Instant, CompletableFuture<Optional<Set<UUID>>>> meetings;
    private final Map<UUID, Object> generations = new HashMap<>();
    private final Consumer<Runnable> dispatchMain;
    private final Consumer<String> log;
    private final Map<UUID, Handed> sent = new HashMap<>();
    private int cursor;
    private Pass running;

    /** Friends, pastimes and standing as handed over. */
    private record Handed(List<UUID> friends, List<ResidentRelations.Pastime> pastimes,
                          ResidentRelationsPort.Standing standing, Optional<Set<UUID>> metPlayers) {
    }

    /** One pass's tally. */
    private static final class Pass {
        private int waiting;
        private int written;
        private int unchanged;
        private int refused;
        private int failed;
        private final Set<String> codes = new TreeSet<>();
    }

    /**
     * @param port the behavior owner's relations port, resolved at each pass; empty without it
     * @param recall a character's memories, newest first, read off the server thread
     * @param dispatchMain runs a task on the server thread
     * @param log receives the operator lines
     */
    public ResidentRelationsSync(Supplier<Optional<ResidentRelationsPort>> port,
                                 Function<UUID, CompletableFuture<List<ActorMemoryEntry>>> recall,
                                 BiFunction<UUID, Instant, CompletableFuture<Optional<Set<UUID>>>> meetings,
                                 Consumer<Runnable> dispatchMain, Consumer<String> log) {
        this.port = Objects.requireNonNull(port, "port");
        this.recall = Objects.requireNonNull(recall, "recall");
        this.meetings = Objects.requireNonNull(meetings, "meetings");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.log = Objects.requireNonNull(log, "log");
    }

    private record Read(List<ActorMemoryEntry> memories, Optional<Set<UUID>> players) { }

    /** Withdraw stale absence before a new publication write; late reads cannot restore it. Server thread. */
    public void meetingChanged(UUID characterId) {
        try {
            Optional<ResidentRelationsPort> owner = port.get();
            if (owner.isEmpty() || !owner.orElseThrow().residents().contains(characterId)) {
                return;
            }
            generations.put(characterId, new Object());
            sent.remove(characterId);
            String code = owner.orElseThrow().unknownMeetings(characterId);
            if (!ResidentRelationsPort.SET.equals(code)) {
                write("Resident recognition invalidation failed: code=" + code);
            }
        } catch (RuntimeException | LinkageError failure) {
            write("Resident recognition invalidation failed: code=villagers_unavailable");
        }
    }

    /** Starts a pass unless one is still running. Server thread. */
    public void sync() {
        if (running != null) {
            return;
        }
        Optional<ResidentRelationsPort> owner;
        List<UUID> roster;
        try {
            owner = Objects.requireNonNull(port.get(), "port");
            roster = owner.map(ResidentRelationsPort::residents).orElse(List.of());
        } catch (RuntimeException | LinkageError failure) {
            return;
        }
        if (roster.isEmpty()) {
            return;
        }
        sent.keySet().retainAll(new HashSet<>(roster));
        generations.keySet().retainAll(new HashSet<>(roster));
        Set<UUID> residents = Set.copyOf(roster);
        List<UUID> batch = new ArrayList<>();
        for (int taken = 0; taken < Math.min(PER_PASS, roster.size()); taken++) {
            batch.add(roster.get((cursor + taken) % roster.size()));
        }
        cursor = (cursor + batch.size()) % roster.size();
        Pass pass = new Pass();
        pass.waiting = batch.size();
        running = pass;
        for (UUID characterId : batch) {
            CompletableFuture<List<ActorMemoryEntry>> read;
            try {
                read = Objects.requireNonNull(recall.apply(characterId), "recall");
            } catch (RuntimeException failure) {
                read = CompletableFuture.failedFuture(failure);
            }
            Object generation = generations.computeIfAbsent(characterId, ignored -> new Object());
            CompletableFuture<Optional<Set<UUID>>> met;
            try {
                met = owner.orElseThrow().createdAt(characterId)
                        .map(created -> meetings.apply(characterId, created))
                        .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()));
            } catch (RuntimeException failure) {
                met = CompletableFuture.failedFuture(failure);
            }
            var recognition = met.handle((players, failure) -> failure == null && players != null
                    ? players.map(Set::copyOf).filter(known -> known.size() <= 64) : Optional.<Set<UUID>>empty());
            read.handle((recalled, failure) -> failure == null ? recalled : null)
                    .thenCombine(recognition, (recalled, players) -> new Read(recalled, players))
                    .whenComplete((snapshot, failure) -> {
                try {
                    dispatchMain.accept(() -> handed(pass, owner.orElseThrow(), residents, characterId,
                            failure == null ? snapshot : new Read(null, Optional.empty()), generation));
                } catch (RuntimeException refused) {
                    // A disabled plugin's scheduler refuses the task; the pass simply ends with it.
                }
            });
        }
    }

    private void handed(Pass pass, ResidentRelationsPort owner, Set<UUID> residents, UUID characterId,
                        Read snapshot, Object generation) {
        List<ActorMemoryEntry> recalled = snapshot.memories();
        Optional<Set<UUID>> players = generations.get(characterId) == generation
                ? snapshot.players() : Optional.empty();
        try {
            if (recalled == null) {
                owner.unknownMeetings(characterId);
                sent.remove(characterId);
                pass.failed++;
                return;
            }
            ResidentRelations relations = ResidentRelations.of(recalled, PersonaTraits.of(characterId));
            java.util.function.Predicate<UUID> neighbour = other -> residents.contains(other) && !other.equals(characterId);
            Handed handed = new Handed(relations.friends().stream().filter(neighbour).toList(), relations.pastimes(),
                    new ResidentRelationsPort.Standing(relations.likedResidents().stream().filter(neighbour).toList(),
                            relations.avoidedResidents().stream().filter(neighbour).toList(), relations.likedPlayers(),
                            relations.avoidedPlayers()), players);
            if (handed.equals(sent.get(characterId))) {
                pass.unchanged++;
                return;
            }
            String code = owner.hand(characterId, handed.friends(), handed.pastimes(), handed.standing(), handed.metPlayers());
            if (FRIEND_REFUSALS.contains(code)) {
                // Tried once more with no resident named at all, so the pastimes and players still go.
                pass.codes.add(code);
                handed = new Handed(List.of(), handed.pastimes(), new ResidentRelationsPort.Standing(List.of(),
                        List.of(), handed.standing().likedPlayers(), handed.standing().dislikedPlayers()), handed.metPlayers());
                code = owner.hand(characterId, handed.friends(), handed.pastimes(), handed.standing(), handed.metPlayers());
            }
            if (ResidentRelationsPort.SET.equals(code)) {
                sent.put(characterId, handed);
                pass.written++;
                write("Resident relations set: character=" + characterId + " friends=" + handed.friends().size()
                        + " liked=" + (handed.standing().likedResidents().size() + handed.standing().likedPlayers().size())
                        + " disliked=" + (handed.standing().dislikedResidents().size()
                        + handed.standing().dislikedPlayers().size())
                        + " pastimes=" + String.join(",", handed.pastimes().stream()
                        .map(pastime -> pastime.name().toLowerCase(java.util.Locale.ROOT)).toList()));
            } else {
                pass.refused++;
                pass.codes.add(code);
            }
        } catch (RuntimeException | LinkageError failure) {
            pass.failed++;
        } finally {
            if (--pass.waiting == 0) {
                running = null;
                if (pass.written + pass.refused + pass.failed > 0) {
                    write("Resident relations: written=" + pass.written + " unchanged=" + pass.unchanged
                            + " refused=" + pass.refused + " failed=" + pass.failed + " codes="
                            + (pass.codes.isEmpty() ? "none" : String.join(",", pass.codes)));
                }
            }
        }
    }

    private void write(String line) {
        try {
            log.accept(line);
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what is handed over.
        }
    }
}
