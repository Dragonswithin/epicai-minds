package ai.epic.minds.runtime.ingest;

import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.MemoryWriteResult;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Turns what a village lives through together into the memories of the residents who lived there
 * then (roadmap item 24, part one): a neighbour's death and how, who came in a dead resident's
 * place, an alarm raised and ended, a neighbour going hungry and eating again (its own hunger
 * is its body's, told by its mood, and not remembered here), and a hostile creature a resident
 * killed at the village, which the killer remembers as its own deed and its neighbours as what
 * happened there.
 *
 * <p>{@link #happened} accepts already-attributed immutable evidence, initially projected on
 * the server thread; replay may sequence later writes on the storage worker. It reads no live
 * actor or behavior API. Each happening becomes one line for each of its witnesses, worded here in code and asked of no model,
 * and stored through the same {@link ObservedMemoryPort} as every event memory, as an observed
 * event with no player and no topic: it is the resident's own life, which {@code TurnMemories}
 * shows among what it remembers. A new resident remembers coming in its predecessor's place in its
 * own words. A line names residents only, never a player. A death's cause is Core's damage type in
 * plain words ({@link #how}); one not known says only that the neighbour died. A memory's source id
 * is made from the character and the happening's id, so the same happening told twice is stored
 * once. A guard may kill many of one kind in a night, so a kill's source id is made instead from
 * the killer, the creature and the hour ({@link #KILLS_KEPT_PER}): each witness keeps one line for
 * each killer and kind of creature an hour, and the rest are stored as duplicates of it. Each happening that stored anything leaves one operator line, {@code Village event
 * memories: kind=<kind> witnesses=<n> village=<key>}, with nothing said in it.
 *
 * <p>Nothing blocks: the returned future acknowledges durable writes on the memory worker.
 * Until the replay adapter is installed, the live-only subscription still owns no retry/cursor.
 * Off with {@code ingestion.enabled}, by not being installed.
 */
public final class VillageEventMemories {
    /** Core's damage types, in the words a neighbour would use for how somebody died. */
    private static final Map<String, String> HOW = Map.ofEntries(
            Map.entry("mob_attack", "killed by a monster"), Map.entry("mob_attack_no_aggro", "killed by a monster"),
            Map.entry("arrow", "shot"), Map.entry("mob_projectile", "shot"), Map.entry("trident", "struck down"),
            Map.entry("player_attack", "killed by a stranger"), Map.entry("player_explosion", "killed in a blast"),
            Map.entry("explosion", "killed in a blast"), Map.entry("lava", "burned in lava"),
            Map.entry("in_fire", "burned"), Map.entry("on_fire", "burned"), Map.entry("drown", "drowned"),
            Map.entry("fall", "killed in a fall"), Map.entry("starve", "starved"), Map.entry("freeze", "frozen"),
            Map.entry("in_wall", "smothered"), Map.entry("cactus", "killed by cactus"),
            Map.entry("sweet_berry_bush", "killed in a thorn bush"), Map.entry("lightning_bolt", "struck by lightning"),
            Map.entry("magic", "killed by a witch's brew"), Map.entry("wither", "withered away"));

    /** How long a resident keeps one memory of the same killer killing the same kind of creature. */
    static final java.time.temporal.ChronoUnit KILLS_KEPT_PER = java.time.temporal.ChronoUnit.HOURS;

    private final ObservedMemoryPort memory;
    private final Consumer<String> log;

    /** @param log receives the operator line of each happening remembered */
    public VillageEventMemories(ObservedMemoryPort memory, Consumer<String> log) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.log = Objects.requireNonNull(log, "log");
    }

    /**
     * Acknowledges only after every intended witness write is ACCEPTED or DUPLICATE.
     * Writes are sequenced without blocking, so one large recipient list cannot repeatedly
     * exhaust the memory queue ahead of its own later witnesses. Replay owns retries/cursors.
     */
    public CompletableFuture<Void> happened(VillageLifePort.Happening happening) {
        Objects.requireNonNull(happening, "happening");
        CompletableFuture<Integer> written = CompletableFuture.completedFuture(0);
        for (VillageLifePort.Witness witness : happening.witnesses()) {
            Optional<String> line = line(happening, witness);
            if (line.isEmpty()) {
                continue;
            }
            written = written.thenCompose(count -> {
                try {
                    return Objects.requireNonNull(memory.rememberObserved(witness.actorId(), witness.characterId(),
                            source(happening, witness), line.orElseThrow(), Optional.empty(), Optional.empty()), "stored")
                            .thenApply(result -> switch (Objects.requireNonNull(result, "result")) {
                                case ACCEPTED -> count + 1;
                                case DUPLICATE -> count;
                                case SOURCE_CONFLICT, STALE_BINDING -> throw new IllegalStateException(
                                        "Village memory evidence was not committed: " + result);
                            });
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            });
        }
        return written.thenAccept(count -> {
            if (count > 0) {
                try {
                    log.accept("Village event memories: kind=" + happening.kind().name().toLowerCase(java.util.Locale.ROOT)
                            + " witnesses=" + count + " village=" + happening.villageKey());
                } catch (RuntimeException ignored) {
                    // A logger that fails must not change a durable acknowledgement.
                }
            }
        });
    }

    /** What this witness remembers of it, in its own words, or nothing for one it does not concern. */
    static Optional<String> line(VillageLifePort.Happening happening, VillageLifePort.Witness witness) {
        boolean self = happening.subject().filter(witness.characterId()::equals).isPresent();
        return switch (happening.kind()) {
            case DIED -> self ? Optional.empty() : Optional.of(happening.subjectName().orElseThrow() + " died, "
                    + how(happening.cause()) + ".");
            case REPLACED -> Optional.of(self
                    ? "I came to live here in the place of " + happening.predecessorName().orElseThrow() + ", who died."
                    : happening.subjectName().orElseThrow() + " came to live here in the place of "
                            + happening.predecessorName().orElseThrow() + ".");
            case ALARM_RAISED -> Optional.of(happening.raid() ? "Raiders attacked the village, and the alarm was raised."
                    : "Monsters got into the village, and the alarm was raised.");
            case ALARM_ENDED -> Optional.of("The alarm in the village ended, and it was safe again.");
            case STARVING -> self ? Optional.empty() : Optional.of(happening.subjectName().orElseThrow()
                    + " is starving, with no food, and has left work to find some.");
            case AT_THE_EDGE -> self ? Optional.empty() : Optional.of(happening.subjectName().orElseThrow()
                    + " is close to starving, does no work and waits at home for food.");
            case FED -> self ? Optional.empty() : Optional.of(happening.subjectName().orElseThrow()
                    + " has eaten again after going hungry.");
            case HOSTILE_KILLED -> Optional.of((self ? "I" : happening.subjectName().orElseThrow()) + " killed "
                    + creature(happening.cause().orElseThrow()) + " that came at the village.");
        };
    }

    /** {@code minecraft:zombie_villager} as {@code a zombie villager}. */
    static String creature(String typeKey) {
        String words = typeKey.substring(typeKey.indexOf(':') + 1).replace('_', ' ').toLowerCase(java.util.Locale.ROOT);
        return ("aeiou".indexOf(words.isEmpty() ? 'x' : words.charAt(0)) >= 0 ? "an " : "a ") + words;
    }

    /** How somebody died, in a neighbour's words; a cause not known says only that they died. */
    static String how(Optional<String> cause) {
        return cause.map(type -> HOW.getOrDefault(type.substring(type.indexOf(':') + 1), "")).filter(words -> !words.isEmpty())
                .orElse("and nobody saw how");
    }

    private static ActorMemorySource source(VillageLifePort.Happening happening, VillageLifePort.Witness witness) {
        String which = happening.kind() == VillageLifePort.Kind.HOSTILE_KILLED
                ? "hostile_killed/" + happening.subject().orElseThrow() + "/" + happening.cause().orElseThrow() + "/"
                + happening.at().truncatedTo(KILLS_KEPT_PER)
                : happening.id();
        boolean coalesced = happening.kind() == VillageLifePort.Kind.HOSTILE_KILLED;
        // Older kill receipts hashed their differing exact times under one hourly ID. Keep those
        // receipts intact; the corrected namespace has one canonical payload/time per bucket.
        String namespace = coalesced ? "epicai-minds/village-life-kill-v2/" : "epicai-minds/village-life/";
        UUID id = UUID.nameUUIDFromBytes((namespace + witness.characterId() + "/" + which)
                .getBytes(StandardCharsets.UTF_8));
        return new ActorMemorySource(id, ActorMemorySource.Kind.OBSERVED_EVENT,
                coalesced ? happening.at().truncatedTo(KILLS_KEPT_PER) : happening.at());
    }
}
