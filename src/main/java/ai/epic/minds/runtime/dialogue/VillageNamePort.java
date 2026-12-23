package ai.epic.minds.runtime.dialogue;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What the owner of village life can say of a village for the naming of it, and where a name
 * written for it is kept.
 *
 * <p>A village's name is the one thing about it this plugin writes, and it writes it once: a model
 * is asked for a name that fits the village, and the name is handed to Villagers, which keeps it
 * and returns it with everything else it tells of the village. This Minds-owned port carries that
 * without any Villagers or Core type. Its implementer is {@code VillagerVillageNames}, present only
 * when Villagers is. {@link VillageNames} decides when a village
 * is named and {@link VillageNamePrompt} what the request says; this plugin keeps no copy of a
 * name, so a resident's prompt reads it back from Villagers through {@link VillagePlacesPort}.
 * An operator may set a village's name by hand or have it written again, and an
 * AI assistant with full access may set one. {@link VillageRenaming} does both, through
 * {@link #villageAt}, {@link #names} and {@link #rename}.
 *
 * <p>The port is asked on the server thread and must not block or load chunks. An implementer that
 * cannot answer returns empty or false rather than throwing.
 */
public interface VillageNamePort {
    /**
     * A village as its owner describes it now, in the plain facts a name can be made from.
     *
     * @param villageKey the owner's key for the village, under which a name is stored; it reaches
     *     no model
     * @param name the name it already has, when it has one
     * @param biomeKey the kind of country at its centre, as the game names it, such as
     *     {@code minecraft:taiga}
     * @param blocksAboveSea how far its centre stands above the level of the sea, negative below it
     * @param residents how many people live in it
     * @param trades how many follow each trade, by the owner's profession id
     * @param houses its houses, when the owner has counted them
     * @param fields whether its people work fields
     * @param quarry whether it has a quarry
     * @param wall whether a wall is planned or built around it
     * @param meetingWell whether it has a bell or well its people meet at
     * @param nearest the nearest other village the owner knows of now; empty means not known, never
     *     that there is none
     * @param namesTaken the names other villages already have
     */
    record Facts(String villageKey, Optional<String> name, String biomeKey, int blocksAboveSea, int residents,
                 Map<String, Integer> trades, Optional<Integer> houses, boolean fields, boolean quarry, boolean wall,
                 boolean meetingWell, Optional<VillagePlacesPort.Neighbour> nearest, List<String> namesTaken) {
        public Facts {
            Objects.requireNonNull(villageKey, "villageKey");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(biomeKey, "biomeKey");
            // Kept in the owner's order, so the same village always makes the same request.
            trades = Collections.unmodifiableMap(new LinkedHashMap<>(trades));
            Objects.requireNonNull(houses, "houses");
            Objects.requireNonNull(nearest, "nearest");
            namesTaken = List.copyOf(namesTaken);
            if (villageKey.isBlank() || residents < 0) {
                throw new IllegalArgumentException("A village has a key and no fewer than no residents.");
            }
        }
    }

    /** The village the resident with this Core actor id lives in, or empty when it cannot be said now. */
    Optional<Facts> describe(UUID actorId);

    /**
     * A village whose name somebody may change: the one an operator stands in, or the one an AI
     * assistant gives the key of.
     *
     * @param villageKey the owner's key for the village
     * @param name the name it has, when it has one
     * @param namesTaken the names other villages have
     */
    record Standing(String villageKey, Optional<String> name, List<String> namesTaken) {
        public Standing {
            Objects.requireNonNull(villageKey, "villageKey");
            Objects.requireNonNull(name, "name");
            namesTaken = List.copyOf(namesTaken);
        }

        /**
         * One of the villages {@link VillageNamePort#names} gives, beside the names of the rest.
         *
         * @param villageKey a key that {@code names} holds
         */
        public static Standing among(String villageKey, Map<String, Optional<String>> names) {
            return new Standing(villageKey, names.get(villageKey), names.entrySet().stream()
                    .filter(other -> !other.getKey().equals(villageKey))
                    .flatMap(other -> other.getValue().stream()).toList());
        }
    }

    /**
     * Every village on the owner's record by its key, each with its name when it has one.
     *
     * @return empty when they cannot be said now, which includes that one village's name cannot: a
     *     village is never passed off as nameless, nor its name as free
     */
    default Optional<Map<String, Optional<String>>> names() {
        return Optional.empty();
    }

    /**
     * The village whose extent holds this spot, or empty when none does or it cannot be said now.
     * An owner that cannot say answers empty.
     */
    default Optional<Standing> villageAt(UUID worldId, double x, double y, double z) {
        return Optional.empty();
    }

    /**
     * Sets, replaces or clears a village's name at somebody's word.
     *
     * @param name the new name, or empty to leave the village without one
     * @return whether the owner took the change; an owner that cannot rename answers false
     */
    default boolean rename(String villageKey, Optional<String> name) {
        return false;
    }

    /**
     * Gives a village its name, unless it has one already.
     *
     * @param villageKey the village, as {@link Facts#villageKey()}
     * @param name the name to keep
     * @return the name the village now has, which is another one if it had been named meanwhile;
     *     empty when it could not be stored
     */
    Optional<String> store(String villageKey, String name);
}
