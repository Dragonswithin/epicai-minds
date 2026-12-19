package ai.epic.minds.runtime.dialogue;

import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;

/**
 * Resolves the player's explicit resident name on the Paper server thread. Only nearby visible
 * bodies passing the ordinary {@link PlayerDialoguePort} identity, world and reach checks take
 * part in matching. A unique match delegates to {@link PlayerDialogueService#openNamed}, the same
 * admission and focus used by a right-click. Lookup neither publishes speech nor consumes a turn.
 */
final class NamedResidentReply {
    private final double reach;
    private final PlayerDialoguePort port;
    private final PlayerDialogueService dialogue;

    NamedResidentReply(double reach, PlayerDialoguePort port, PlayerDialogueService dialogue) {
        this.reach = reach;
        this.port = java.util.Objects.requireNonNull(port);
        this.dialogue = java.util.Objects.requireNonNull(dialogue);
    }

    /** Returns an optional private notice. The dialogue service presents a successful opening itself. */
    Optional<String> open(Player player, String name) {
        if (!player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)) {
            return Optional.of("You do not have permission to talk with residents.");
        }
        if (name.isBlank() || name.length() > 128) {
            return Optional.of("Use /reply <resident name> or /minds reply <resident name>.");
        }
        UUID playerId = player.getUniqueId();
        Location origin = player.getLocation();
        DialogueTarget match = null;
        for (Entity body : player.getNearbyEntities(reach, reach, reach)) {
            if (!(body instanceof Mannequin) || !player.canSee(body) || !player.getWorld().equals(body.getWorld())
                    || !(origin.distanceSquared(body.getLocation()) <= reach * reach)) {
                continue;
            }
            UUID id = body.getUniqueId();
            var read = port.captureOpen(playerId, id);
            if (!read.succeeded() || read.value().filter(target -> target.playerId().equals(playerId)
                    && target.entityId().equals(id) && target.residentName().equalsIgnoreCase(name)).isEmpty()) {
                continue;
            }
            if (match != null && !match.entityId().equals(id)) {
                return Optional.of("More than one nearby resident has that name. Move closer to just one and try again.");
            }
            match = read.value().orElseThrow();
        }
        if (match == null) {
            return Optional.of("No resident with that name is available within speaking distance.");
        }
        String result = dialogue.openNamed(match);
        if (PlayerDialogueService.OPENED.equals(result) || PlayerDialogueService.SWITCHING.equals(result)) {
            return Optional.empty();
        }
        return Optional.of("That resident cannot talk with you right now.");
    }
}
