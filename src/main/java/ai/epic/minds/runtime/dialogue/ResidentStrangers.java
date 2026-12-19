package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Finds the residents near an operator that have never met that operator's player, for
 * {@code /minds strangers} ({@link MindsOperatorCommand}): a scripted player's scenario then talks
 * with a resident that holds no history of it, chosen by rule and not by name (team-lead,
 * 2026-11-15, after six scenarios failed with the one resident every scenario had chosen).
 *
 * <p>The caller gives the residents it found, nearest first, on the server thread. At most
 * {@link #MOST_ASKED} that are awake and free ({@link FirstWords#quiet} is false) are each asked of
 * storage, through the supplied {@code knows}, whether the character keeps any memory of the
 * player; a read that fails counts as knowing, so that a resident is never named a stranger in
 * error. When every read is in, the replies are handed back through {@code dispatch} (the server
 * thread in the plugin): one {@code Stranger: <name> role=<profession> entity=<uuid>} for each
 * stranger in the order given, then {@code Strangers: <n> of <asked>}. No model is asked and
 * nothing is stored; a name is a resident's, never a player's.
 */
public final class ResidentStrangers {
    /** How far from the operator residents are looked for, in blocks. */
    static final double RADIUS_BLOCKS = 48.0;
    /** Most residents asked about in one listing. */
    static final int MOST_ASKED = 8;

    /** Nothing is ever a stranger: for a command with no storage behind it. */
    public static ResidentStrangers none() {
        return new ResidentStrangers((character, player) -> CompletableFuture.completedFuture(true), Runnable::run);
    }

    /** A resident body found near the operator. */
    record Candidate(UUID entityId, VillagerMindContext resident) {
        Candidate {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(resident, "resident");
        }
    }

    private final BiFunction<UUID, UUID, CompletableFuture<Boolean>> knows;
    private final Consumer<Runnable> dispatch;

    /**
     * @param knows whether a character (first) keeps any memory of a player (second)
     * @param dispatch runs the replies where they may be sent
     */
    public ResidentStrangers(BiFunction<UUID, UUID, CompletableFuture<Boolean>> knows, Consumer<Runnable> dispatch) {
        this.knows = Objects.requireNonNull(knows, "knows");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
    }

    /** Lists the strangers among these residents, nearest first, to {@code reply}. */
    void list(UUID player, List<Candidate> nearestFirst, Consumer<String> reply) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(reply, "reply");
        List<Candidate> asked = nearestFirst.stream().filter(candidate -> !FirstWords.quiet(candidate.resident()))
                .limit(MOST_ASKED).toList();
        List<CompletableFuture<Boolean>> reads = new ArrayList<>();
        for (Candidate candidate : asked) {
            CompletableFuture<Boolean> read;
            try {
                read = Objects.requireNonNull(knows.apply(candidate.resident().characterId(), player), "knows");
            } catch (RuntimeException failure) {
                read = CompletableFuture.completedFuture(true);
            }
            reads.add(read.exceptionally(failure -> true));
        }
        CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).whenComplete((ignored, failure) -> dispatch.accept(() -> {
            int strangers = 0;
            for (int index = 0; index < asked.size(); index++) {
                if (!reads.get(index).getNow(true)) {
                    strangers++;
                    VillagerMindContext resident = asked.get(index).resident();
                    reply.accept("Stranger: " + resident.displayName() + " role=" + resident.profession() + " entity="
                            + asked.get(index).entityId());
                }
            }
            reply.accept("Strangers: " + strangers + " of " + asked.size());
        }));
    }
}
