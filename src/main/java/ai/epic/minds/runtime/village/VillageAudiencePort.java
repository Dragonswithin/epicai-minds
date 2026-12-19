package ai.epic.minds.runtime.village;

import java.util.List;
import java.util.UUID;

/**
 * Who is near enough to hear a resident, and the way to let them hear it.
 *
 * <p>Residents talk with each other only while somebody who may have a model asked on their
 * account is there to hear it, so {@link #listeners} answers with exactly those players: online,
 * holding the permission to talk with residents, and within hearing of the resident's body. That
 * check is what ties the spend of a talk nobody asked for to a player allowed to cause spend, and
 * a player without the permission neither starts a talk by standing near nor is shown its lines.
 * Both methods are called on the server thread and answer with nothing when they cannot read.
 */
public interface VillageAudiencePort {
    /** The players who may be shown this resident's talk now; empty when none, or when its body cannot be read. */
    List<UUID> listeners(UUID actorId);

    /** Shows one player one literal line; a player who has left is skipped. */
    void tell(UUID playerId, UUID actorId, UUID characterId, String line);
    /** Ends a captured source: successful speech may drain already accepted pages; abort drops them. */
    default void ended(UUID actorId, UUID characterId, boolean spoken) { }

}
