package ai.epic.minds.runtime.ingest;

import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Decides which Core events a resident remembers and how each becomes one first-person line.
 *
 * <p>Only events about one actor that a person would recall are kept: a player attacking the
 * body, a player building or breaking blocks within its sight or hearing (Core API 2.107), fleeing
 * a threat, a guard driving a threat off or falling back, escaping fire, drowning or contact harm,
 * and being woken by damage. Navigation, inventory, world-action, spawn and diagnostic events are
 * routine mechanics and are dropped here; a completed fishing is read back from its receipt by
 * {@code CoreEventIngestion} and worded by {@link CatchMemoryPolicy}, and a settled exchange by
 * {@link ExchangeMemoryPolicy}. The lines are fixed facts, not model output; they carry no
 * damage numbers, block counts or coordinates.
 *
 * <p>Two such lines are about a player. An attack is remembered with that player and the topic
 * {@link #ATTACK_TOPIC}, and witnessed building with that player and the topic
 * {@link #BUILDING_TOPIC}, so what a resident tells one player about another's doings follows the
 * same rule as what it tells of another's words. The line itself names nobody: it calls the
 * player {@link ActorMemoryEntry#UNNAMED_PLAYER}, and whoever reads the memory for somebody says
 * who that was in the words the character has for them ({@link ActorMemoryEntry#naming}).
 *
 * <p>Witnessed building is how a resident comes to know who built what, and only as far as it
 * could: Core reports an account for each half minute a player's hand-placed or hand-broken
 * blocks were in that actor's hearing or clear sight, and fewer than
 * {@value #MIN_WITNESSED_CHANGES} blocks in one account are not worth remembering. The line says
 * what the player was doing and with what, and leaves where to its caller: it carries the
 * {@link Spot} the work centred on, which {@code CoreEventIngestion} turns into a place the
 * witness would name, or "near me". Core does not say whether the witness was awake.
 *
 * <p>What such a line leaves behind is told here too, since the lines are this class's to word:
 * {@link #lingering} says whether a stored memory is of being hurt, of a fright or of seeing a
 * threat off, so that {@code LingeringMood} can colour a resident's talk for a while after it.
 *
 * <p>Repeats coalesce deterministically: an observation's source id hashes the character, the
 * observation key (which includes the player for attacks) and the fixed time window holding the
 * event. The first event in a window commits and later ones meet the existing receipt, so a
 * replay after restart produces the same single memory. This class is pure and stateless.
 */
public final class CoreEventMemoryPolicy {
    private static final long SHORT_WINDOW_SECONDS = 600;
    private static final long LONG_WINDOW_SECONDS = 1800;
    private static final String PLAYER = "{player}";
    private static final String WHERE = "{where}";
    /** The stored topic of a line about the player who attacked: something to be wary of. */
    public static final String ATTACK_TOPIC = "danger";
    /** The stored topic of a line about a player seen building or breaking: something about a place. */
    public static final String BUILDING_TOPIC = "places";
    /** The fewest blocks placed and broken in one of Core's accounts for it to be remembered. */
    static final int MIN_WITNESSED_CHANGES = 4;
    /** Where the work was, when nothing better can be said. */
    static final String NEAR_ME = "near me";
    private static final String THREAT_FLIGHT = "I had to run from a threat.";
    private static final String GUARD_DROVE_OFF = "I drove off a threat while on guard.";
    private static final String GUARD_RETREAT = "I had to fall back from a fight.";
    private static final String NEARLY_DROWNED = "I nearly drowned but got back to air.";
    private static final String CAUGHT_FIRE = "I caught fire and got clear of it.";
    private static final String GOT_CLEAR = "I got clear of something that was hurting me.";
    private static final String WOKEN_BY_HARM = "Something hurt me and woke me in my bed.";
    private static final Set<String> HURTS = Set.of(NEARLY_DROWNED, CAUGHT_FIRE, GOT_CLEAR, WOKEN_BY_HARM);
    private static final Set<String> FRIGHTS = Set.of(THREAT_FLIGHT, GUARD_RETREAT);

    /** What a remembered event still does to a character's spirits for a while after it. */
    public enum Lingering {
        /** It was struck, burned, half drowned or woken by harm. */
        HURT,
        /** It had to run from a threat or fall back from a fight. */
        FRIGHT,
        /** It saw a threat off while on guard. */
        PRIDE
    }

    /**
     * What this stored memory still does to the character's spirits, when it is one of this
     * class's lines: a player's blow (stored under {@link #ATTACK_TOPIC} with that player), a harm
     * escaped, a waking by harm, a flight, a retreat or a threat driven off. Anything else,
     * conversation memories included whatever their topic, leaves nothing.
     */
    public static Optional<Lingering> lingering(ActorMemoryEntry memory) {
        Objects.requireNonNull(memory, "memory");
        if (memory.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT) {
            return Optional.empty();
        }
        if ((memory.counterpart().isPresent() && memory.topic().filter(ATTACK_TOPIC::equals).isPresent())
                || HURTS.contains(memory.summary())) {
            return Optional.of(Lingering.HURT);
        }
        if (FRIGHTS.contains(memory.summary())) {
            return Optional.of(Lingering.FRIGHT);
        }
        return memory.summary().equals(GUARD_DROVE_OFF) ? Optional.of(Lingering.PRIDE) : Optional.empty();
    }

    private CoreEventMemoryPolicy() {
    }

    /**
     * A point in the witness's world that an observation centred on, in block coordinates. It is
     * there to be measured from and is never stored or shown to a model.
     */
    public record Spot(double x, double y, double z) {
    }

    /**
     * One remembered kind of event.
     *
     * @param key coalescing key, unique per kind and counterpart
     * @param windowSeconds width of the coalescing window, positive
     * @param playerId the player the line is about, when it is about one
     * @param template the line, with {@code {player}} where it speaks of that player and
     *     {@code {where}} where it says where a thing was
     * @param topic the stored topic of a line that is about a player; a line about none has no topic
     * @param spot where the thing was, for a line that says where
     */
    public record Observation(String key, long windowSeconds, Optional<UUID> playerId, String template,
                              Optional<String> topic, Optional<Spot> spot) {
        public Observation {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(template, "template");
            Objects.requireNonNull(topic, "topic");
            Objects.requireNonNull(spot, "spot");
            if (windowSeconds < 1 || playerId.isPresent() != template.startsWith(PLAYER)
                    || playerId.isPresent() != topic.isPresent() || spot.isPresent() != template.contains(WHERE)) {
                throw new IllegalArgumentException("Observation window, player, topic or place is inconsistent.");
            }
        }

        /** An observation that says nothing of where, with the attack topic when it is about a player. */
        public Observation(String key, long windowSeconds, Optional<UUID> playerId, String template) {
            this(key, windowSeconds, playerId, template, playerId.map(ignored -> ATTACK_TOPIC), Optional.empty());
        }

        /** The line as it is stored when nothing is known of where: a place in it reads {@value #NEAR_ME}. */
        public String summary() {
            return summary(Optional.empty());
        }

        /**
         * The line as it is stored: a player in it is {@link ActorMemoryEntry#UNNAMED_PLAYER}, never a name.
         *
         * @param where the place the witness would name for {@link #spot}, such as
         *     {@code by the village bell}; empty reads {@value #NEAR_ME}
         */
        public String summary(Optional<String> where) {
            Objects.requireNonNull(where, "where");
            return template.replace(PLAYER, "A" + ActorMemoryEntry.UNNAMED_PLAYER.substring(1))
                    .replace(WHERE, where.filter(place -> !place.isBlank()).orElse(NEAR_ME));
        }

        /** The deterministic memory source id for this observation of one character at one time. */
        public UUID sourceId(UUID characterId, Instant occurredAt) {
            long window = Math.floorDiv(occurredAt.getEpochSecond(), windowSeconds);
            return UUID.nameUUIDFromBytes(("epicai-minds/core-event/" + characterId + "/" + key + "/" + window)
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Returns what the event's actor remembers, or empty for an event it does not. */
    public static Optional<Observation> observe(CoreEvent event) {
        Objects.requireNonNull(event, "event");
        if (event.actorId().isEmpty() || event.detail().isEmpty()) {
            return Optional.empty();
        }
        return switch (event.detail().orElseThrow()) {
            case CoreEventDetail.PlayerInteraction interaction
                    when interaction.action() == CoreEventDetail.InteractionAction.ATTACK ->
                    Optional.of(new Observation("player_attacked/" + interaction.playerId(), SHORT_WINDOW_SECONDS,
                            Optional.of(interaction.playerId()), PLAYER + " attacked me."));
            case CoreEventDetail.WitnessedBlockActivity seen
                    when seen.placed() + seen.broken() >= MIN_WITNESSED_CHANGES ->
                    Optional.of(new Observation("player_built/" + seen.playerId(), LONG_WINDOW_SECONDS,
                            Optional.of(seen.playerId()), PLAYER + " was " + work(seen) + " " + WHERE + ".",
                            Optional.of(BUILDING_TOPIC),
                            Optional.of(new Spot(seen.centreX(), seen.centreY(), seen.centreZ()))));
            case CoreEventDetail.ReflexEpisodeChanged reflex -> reflex(reflex, event.stableReference());
            case CoreEventDetail.BedWoken woken when woken.cause().equals("damage") ->
                    Optional.of(new Observation("bed_woken_by_damage", LONG_WINDOW_SECONDS, Optional.empty(),
                            WOKEN_BY_HARM));
            default -> Optional.empty();
        };
    }

    private static String work(CoreEventDetail.WitnessedBlockActivity seen) {
        return work(seen.placed(), seen.broken(), Arrays.asList(seen.commonBlockKeys().split(",")));
    }

    /**
     * What a player was doing with blocks, by whether placing or breaking outweighed the other two
     * to one, with up to two of the commonest blocks as plain words; shared with
     * {@link VillageBuildingTalk}, which words the building Core's block log holds the same way.
     *
     * @param blockKeys namespaced block keys, commonest first
     */
    static String work(int placed, int broken, List<String> blockKeys) {
        String blocks = blockKeys.stream().map(String::strip)
                .filter(key -> !key.isEmpty()).limit(2)
                .map(key -> key.substring(key.indexOf(':') + 1).replace('_', ' ').toLowerCase(Locale.ROOT))
                .collect(Collectors.joining(" and "));
        if (placed >= 2 * broken) {
            return blocks.isEmpty() ? "building" : "building with " + blocks;
        }
        if (broken >= 2 * placed) {
            return blocks.isEmpty() ? "breaking blocks" : "breaking " + blocks;
        }
        return blocks.isEmpty() ? "building and breaking" : "building and breaking, mostly " + blocks + ",";
    }

    private static Optional<Observation> reflex(CoreEventDetail.ReflexEpisodeChanged reflex, Optional<String> reference) {
        ReflexEpisodeKind kind = reflex.kind();
        if (kind == ReflexEpisodeKind.THREAT_FLIGHT && reflex.started()) {
            return Optional.of(new Observation("threat_flight", SHORT_WINDOW_SECONDS, Optional.empty(),
                    THREAT_FLIGHT));
        }
        String outcome = reflex.outcome().orElse("");
        if (kind == ReflexEpisodeKind.GUARD_ENGAGEMENT && !reflex.started()) {
            return switch (outcome) {
                case "threat_gone" -> Optional.of(new Observation("guard_drove_off", SHORT_WINDOW_SECONDS,
                        Optional.empty(), GUARD_DROVE_OFF));
                case "retreat" -> Optional.of(new Observation("guard_retreat", SHORT_WINDOW_SECONDS,
                        Optional.empty(), GUARD_RETREAT));
                default -> Optional.empty();
            };
        }
        if ((kind == ReflexEpisodeKind.HARM_EGRESS || kind == ReflexEpisodeKind.BREATHING_RECOVERY)
                && !reflex.started() && outcome.equals("escaped")) {
            String harm = reference.orElse("");
            String line = switch (harm) {
                case "drowning" -> NEARLY_DROWNED;
                case "alight" -> CAUGHT_FIRE;
                default -> GOT_CLEAR;
            };
            return Optional.of(new Observation("harm_escaped/" + (harm.isEmpty() ? "contact" : harm),
                    LONG_WINDOW_SECONDS, Optional.empty(), line));
        }
        return Optional.empty();
    }
}
