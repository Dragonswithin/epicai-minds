package ai.epic.minds.runtime.village;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.runtime.dialogue.PaperPlayerDialogue;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Player;

/**
 * Captures eligible listeners for {@link VillageTalk}'s resident overhead speech. Only
 * online, living players in the body's world, within hearing range and holding the talk
 * permission are returned. All Paper reads stay on the server thread. A failed position
 * read gives the caller an empty audience.
 */
public final class PaperVillageAudience implements VillageAudiencePort {
    private final Server server;
    private final EpicAiCoreApi core;
    private final double hearingBlocks;
    /**
     * @param hearingBlocks how far from a resident's body a player hears it, in blocks
     */
    public PaperVillageAudience(Server server, EpicAiCoreApi core, double hearingBlocks) {
        this.server = Objects.requireNonNull(server, "server");
        this.core = Objects.requireNonNull(core, "core");
        if (!(hearingBlocks > 0) || !Double.isFinite(hearingBlocks)) {
            throw new IllegalArgumentException("The hearing radius is a positive number of blocks.");
        }
        this.hearingBlocks = hearingBlocks;
    }

    @Override
    public List<UUID> listeners(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId");
        if (!server.isPrimaryThread()) {
            return List.of();
        }
        try {
            ApiResult<PhysicalStateSnapshot> physical = core.state().physical(new ActorId(actorId));
            if (!physical.succeeded()) {
                return List.of();
            }
            WorldPosition body = physical.value().orElseThrow().position();
            List<UUID> hearing = new ArrayList<>();
            for (Player player : server.getOnlinePlayers()) {
                if (!player.isOnline() || player.isDead() || !player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)
                        || !body.worldId().equals(player.getWorld().getUID())) {
                    continue;
                }
                Location at = player.getLocation();
                double x = body.x() - at.getX();
                double y = body.y() - at.getY();
                double z = body.z() - at.getZ();
                double squared = x * x + y * y + z * z;
                if (Double.isFinite(squared) && squared <= hearingBlocks * hearingBlocks) {
                    hearing.add(player.getUniqueId());
                }
            }
            return List.copyOf(hearing);
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    /** VillageTalk delivers the line once through its resident speech port to the captured audience. */
    @Override
    public void tell(UUID playerId, UUID actorId, UUID characterId, String line) { }
}
