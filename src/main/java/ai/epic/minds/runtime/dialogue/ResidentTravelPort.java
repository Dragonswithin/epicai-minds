package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What the owner of village life can say of the travelling traders: the trip a resident is on,
 * and the traders from elsewhere who are in a resident's village now.
 *
 * <p>A trader carries its village's surplus to another village, sells and buys there and comes
 * home; when it goes, where and what it trades for are all Villagers'. This Minds-owned port only
 * lets a trader say where it is from and what it came for, and its hosts say who has come, without
 * any Villagers or Core type. Its implementer is {@code VillagerTraderVisits}, present only when
 * Villagers is. {@link VillageKnowledge} turns the answers into
 * what one resident knows.
 *
 * <p>The port is asked on the server thread and must not block or load chunks. An implementer that
 * cannot answer returns empty rather than throwing. A village is told by the name it has been
 * given, when it has one, never by its key.
 */
public interface ResidentTravelPort {
    /** Where a trip stands. */
    enum Stage {
        /** Loading at home or on the road to the other village. */
        OUTBOUND,
        /** In the other village, selling and buying. */
        VISITING,
        /** On the road home, or unloading there. */
        RETURNING
    }

    /**
     * A trading trip under way.
     *
     * @param home the name of the trader's own village, when it has one
     * @param host the name of the village it goes to, when that village has one
     * @param carried what the trader took from home to sell, each as a count and a thing, such as
     *     {@code 16 bread}
     * @param wanted the things its village asked it to find, as plain words
     */
    record Trip(Stage stage, Optional<String> home, Optional<String> host, List<String> carried, List<String> wanted) {
        public Trip {
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(home, "home");
            Objects.requireNonNull(host, "host");
            carried = List.copyOf(carried);
            wanted = List.copyOf(wanted);
        }
    }

    /**
     * A trader from another village who is in this one now.
     *
     * @param name the trader's name
     * @param trade its trade, as Villagers labels it
     * @param from the name of the village it came from, when that village has one
     * @param selling what it brought to sell, each as a count and a thing, such as {@code 64 oak log};
     *     its hosts are told, so that none of them takes a baker who came with logs for a seller of
     *     bread
     */
    record Visitor(String name, String trade, Optional<String> from, List<String> selling) {
        /** A visitor of whose goods nothing is known. */
        public Visitor(String name, String trade, Optional<String> from) {
            this(name, trade, from, List.of());
        }

        public Visitor {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(trade, "trade");
            Objects.requireNonNull(from, "from");
            selling = List.copyOf(selling);
            if (name.isBlank() || trade.isBlank()) {
                throw new IllegalArgumentException("A visiting trader has a name and a trade.");
            }
        }
    }

    /** The trip the resident with this Core actor id is on now, or empty when it is on none. */
    Optional<Trip> tripOf(UUID actorId);

    /** The traders from elsewhere who are now in the village this resident lives in; never itself. */
    List<Visitor> visitorsWith(UUID actorId);
}
