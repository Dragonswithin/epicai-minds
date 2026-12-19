package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What the owner of village life can say about the village a resident lives in.
 *
 * <p>A resident asked "where is the well?" or "whose house is that?" can only answer from facts
 * about its own village, and those belong to Villagers. This Minds-owned port carries them without
 * any Villagers or Core type: the village's extent, whether its alarm is up, its known places
 * with the labels Villagers gives them, its name and its nearest neighbour. Its implementer is
 * {@code VillagerVillagePlaces}, present only when Villagers is. {@link VillageKnowledge} turns the
 * answer into what one resident knows from where it stands.
 *
 * <p>The port is asked on the server thread and must not block or load chunks. An implementer
 * that cannot answer returns empty rather than throwing. Positions are block coordinates in the
 * named world; they exist to measure from and never reach a model.
 */
public interface VillagePlacesPort {
    /**
     * One known place of a village.
     *
     * @param label Villagers' plain label, such as {@code the village bell} or {@code Ada's home}
     * @param homeOf the character whose home this is, for a homestead
     */
    record Place(String label, double x, double y, double z, Optional<UUID> homeOf) {
        public Place {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(homeOf, "homeOf");
            if (label.isBlank() || label.length() > 64) {
                throw new IllegalArgumentException("A place label is 1 to 64 characters.");
            }
        }
    }

    /**
     * The nearest other village, measured between the two centres.
     *
     * @param name its name, when it has one
     * @param paces blocks between the two centres
     * @param direction where it lies from this village, as one of the eight winds, such as
     *     {@code north-east}
     */
    record Neighbour(Optional<String> name, int paces, String direction) {
        public Neighbour {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(direction, "direction");
            if (paces < 0 || direction.isBlank()) {
                throw new IllegalArgumentException("A neighbouring village lies some way off in a named direction.");
            }
        }
    }

    /**
     * A village as its owner knows it now.
     *
     * @param worldId the world the village is in
     * @param radius horizontal reach of the village from its centre, in blocks
     * @param height vertical reach above and below its centre, in blocks
     * @param alarmed whether the village is under attack now
     * @param name the village's name, when it has been given one
     * @param nearest the nearest other village the owner knows of now; empty means not known, never
     *     that there is none
     */
    record Village(UUID worldId, double centerX, double centerY, double centerZ, double radius, double height,
                   boolean alarmed, List<Place> places, Optional<String> name, Optional<Neighbour> nearest) {
        public Village {
            Objects.requireNonNull(worldId, "worldId");
            places = List.copyOf(places);
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(nearest, "nearest");
        }

        /** A village with no name and no neighbour known, as an owner older than those reads tells it. */
        public Village(UUID worldId, double centerX, double centerY, double centerZ, double radius, double height,
                       boolean alarmed, List<Place> places) {
            this(worldId, centerX, centerY, centerZ, radius, height, alarmed, places, Optional.empty(), Optional.empty());
        }

        /** Whether a point lies in the village: within its radius and its height of the centre. */
        public boolean contains(UUID world, double x, double y, double z) {
            double dx = x - centerX;
            double dz = z - centerZ;
            return worldId.equals(world) && dx * dx + dz * dz <= radius * radius && Math.abs(y - centerY) <= height;
        }
    }

    /** The village the resident with this Core actor id lives in, or empty when it cannot be said. */
    Optional<Village> villageOf(UUID actorId);
}
