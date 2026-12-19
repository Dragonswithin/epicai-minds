package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

/**
 * {@link FirstWords.Surroundings} over Paper and EpicAI-Core: which resident bodies stand near a
 * player, whether one has cause to warn them, and which one a player is looking at.
 *
 * <p>{@link #lookedAt} is how a player who comes up to a resident is seen to look at it: the
 * mannequin within talking distance nearest the middle of the player's view, some part of it from
 * feet to head within {@link #LOOK_DEGREES} of that middle, and in the player's line of sight. It is looser than the crosshair
 * used by operator inspection, as a person meeting
 * someone's eye is: on the test server on 2026-11-14 a scripted player that stood a block and a half from a
 * resident and faced it was never greeted, and nothing said why.
 *
 * <p>A resident body is a Paper mannequin within {@link #WARN_BLOCKS} across and
 * {@link #WARN_HEIGHT} up or down of the player, nearest first; whether it is a resident at all is
 * the caller's to ask Villagers. A resident has cause to warn when Core's environment read of its
 * body says it is night ({@link ObservedBodyContext#timeOfDay}, the same words a turn's context
 * uses), or when its own senses see a hostile mob ({@link ActionSenses#read}, the same read a turn's
 * menu uses). A read that fails says no warning. Server thread only; nothing is cached.
 */
public final class PaperFirstWordSurroundings implements FirstWords.Surroundings {
    /** How far across a resident may stand from a player to warn them, in blocks. */
    static final double WARN_BLOCKS = 8;
    /** How far up or down. */
    static final double WARN_HEIGHT = 4;
    /** How far from the middle of a player's view a resident may stand and still be looked at, in degrees. */
    static final double LOOK_DEGREES = 15;
    private static final int MOST_NEAR = 4;
    /** The heights on a body, as shares of its height, any of which a player may be looking at. */
    private static final double[] BODY_POINTS = {0.1, 0.3, 0.5, 0.7, 0.9};

    private final Server server;
    private final EpicAiCoreApi core;
    private final double talkBlocks;

    /**
     * @param talkBlocks how near a player must stand to a resident to be looking at it, in blocks:
     *     the talking distance ({@code dialogue.max-distance-blocks})
     */
    public PaperFirstWordSurroundings(Server server, EpicAiCoreApi core, double talkBlocks) {
        this.server = Objects.requireNonNull(server, "server");
        this.core = Objects.requireNonNull(core, "core");
        if (!(talkBlocks > 0)) {
            throw new IllegalArgumentException("talkBlocks must be positive.");
        }
        this.talkBlocks = talkBlocks;
    }

    /** The resident body this player is looking at within talking distance, if any. Server thread. */
    public Optional<UUID> lookedAt(UUID playerId) {
        Player player = server.getPlayer(playerId);
        if (player == null || !player.isOnline()) {
            return Optional.empty();
        }
        Location eye = player.getEyeLocation();
        Vector facing = eye.getDirection();
        double least = Math.cos(Math.toRadians(LOOK_DEGREES));
        Entity best = null;
        double bestCosine = least;
        for (Entity body : player.getNearbyEntities(talkBlocks, talkBlocks, talkBlocks)) {
            if (!(body instanceof Mannequin) || body.getLocation().distanceSquared(player.getLocation())
                    > talkBlocks * talkBlocks) {
                continue;
            }
            double cosine = -1;
            for (double share : BODY_POINTS) {
                // Anywhere from its feet to its head: a player looks at a person, not at one point of them.
                Vector toward = body.getLocation().toVector().add(new Vector(0, body.getHeight() * share, 0))
                        .subtract(eye.toVector());
                if (toward.lengthSquared() >= 1.0e-6) {
                    cosine = Math.max(cosine, toward.normalize().dot(facing));
                }
            }
            if (cosine >= bestCosine && player.hasLineOfSight(body)) {
                best = body;
                bestCosine = cosine;
            }
        }
        return Optional.ofNullable(best).map(Entity::getUniqueId);
    }

    @Override
    public List<UUID> residentsNear(UUID playerId) {
        Player player = server.getPlayer(playerId);
        if (player == null || !player.isOnline()) {
            return List.of();
        }
        return player.getNearbyEntities(WARN_BLOCKS, WARN_HEIGHT, WARN_BLOCKS).stream()
                .filter(Mannequin.class::isInstance)
                .sorted(Comparator.comparingDouble((Entity body) -> body.getLocation().distanceSquared(player.getLocation())))
                .limit(MOST_NEAR).map(Entity::getUniqueId).toList();
    }

    @Override
    public Optional<String> warning(UUID actorId) {
        try {
            ApiResult<EnvironmentSnapshot> environment = core.perception().environment(new ActorId(actorId));
            if (environment != null && environment.succeeded()
                    && "night".equals(ObservedBodyContext.timeOfDay(environment.value().orElseThrow().worldTime()))) {
                return Optional.of(FirstWords.NIGHT);
            }
            return ActionSenses.read(core, actorId).hostiles().isEmpty() ? Optional.empty()
                    : Optional.of(FirstWords.DANGER);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }
}
