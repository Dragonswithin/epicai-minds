package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.WorldPosition;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort.Place;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort.Village;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What one resident knows of its own village for a turn of conversation, from where it stands.
 *
 * <p>{@link PlayerDialogueService} asks {@link #forTurn} before each model call. The answer is the
 * {@code your_village} context entry: the village's name once it has one, whether the resident is
 * in the village or outside it, whether the alarm is up, the nearest other village when its owner
 * knows of one (its name, and how far and which way it lies from this village), and its places as
 * a villager would give them, by name, paces and compass direction ("the village bell, 23 paces
 * to the north-east"). The resident's own home is {@code your home}; the nearest
 * {@link #MAX_PLACES} other places follow, nearest first. No coordinate, key or identifier is
 * included, so none can be repeated to a player.
 *
 * <p>Of another village a resident knows only that it is there: {@link VillagePlacesPort} answers
 * for the village the actor lives in, so a resident knows nothing of another village's places. With
 * no port (Villagers absent), or when the body's position
 * cannot be read, the village part is left out and the resident simply does not know.
 *
 * <p>Where Villagers has travelling traders ({@link ResidentTravelPort}) the entry also says what
 * a trader needs to speak of its errand and its hosts need to speak of it: for a resident on a
 * trading trip, {@code your_trading_trip} (that it is a travelling trader, where it stands, the
 * village it came from, what it set out with to sell and what its village asked it to find, said
 * to be nothing in particular when that is so), and for a resident whose village has such
 * visitors now, {@code traders_visiting_your_village} (each by name, trade, home village and what
 * it brought to sell).
 * A trader far from a home nobody is standing in may have no village part at all; its trip is
 * told all the same. Server thread only; it reads live state through its suppliers, keeps
 * nothing and changes nothing.
 */
public final class VillageKnowledge {
    /** Most places listed besides the resident's own home. */
    public static final int MAX_PLACES = 12;
    /** How near a known place a spot must be, in blocks, to be said to be by it. */
    public static final double SPOT_BLOCKS = 12.0;
    private static final String[] WINDS = {"south", "south-west", "west", "north-west", "north", "north-east", "east",
            "south-east"};

    private final Supplier<Optional<VillagePlacesPort>> port;
    private final Supplier<Optional<ResidentTravelPort>> travel;
    private final Function<UUID, Optional<WorldPosition>> position;

    /** Knowledge of a village's places alone, with no travelling traders. */
    public VillageKnowledge(Supplier<Optional<VillagePlacesPort>> port, Function<UUID, Optional<WorldPosition>> position) {
        this(port, Optional::empty, position);
    }

    /**
     * @param port the village owner's port, resolved at each use so a lost provider answers nothing
     * @param travel the travelling traders' port, resolved at each use likewise
     * @param position where the body of the resident with this Core actor id stands now
     */
    public VillageKnowledge(Supplier<Optional<VillagePlacesPort>> port, Supplier<Optional<ResidentTravelPort>> travel,
                            Function<UUID, Optional<WorldPosition>> position) {
        this.port = Objects.requireNonNull(port, "port");
        this.travel = Objects.requireNonNull(travel, "travel");
        this.position = Objects.requireNonNull(position, "position");
    }

    /** A source that knows no village: residents are told nothing of their surroundings' places. */
    public static VillageKnowledge none() {
        return new VillageKnowledge(Optional::empty, actor -> Optional.empty());
    }

    /** The {@code your_village} entry for this conversation's resident now, or empty when unknown. */
    public Optional<JsonObject> forTurn(DialogueTarget target) {
        Objects.requireNonNull(target, "target");
        Optional<JsonObject> entry = village(target);
        try {
            Optional<ResidentTravelPort> travels = Objects.requireNonNull(travel.get(), "travel");
            if (travels.isEmpty()) {
                return entry;
            }
            Optional<ResidentTravelPort.Trip> trip = travels.orElseThrow().tripOf(target.actorId());
            List<ResidentTravelPort.Visitor> visitors = travels.orElseThrow().visitorsWith(target.actorId());
            if (trip.isEmpty() && visitors.isEmpty()) {
                return entry;
            }
            JsonObject known = entry.orElseGet(JsonObject::new);
            trip.ifPresent(under -> known.add("your_trading_trip", trip(under)));
            if (!visitors.isEmpty()) {
                known.add("traders_visiting_your_village", visitors(visitors));
            }
            return Optional.of(known);
        } catch (RuntimeException | LinkageError failure) {
            return entry; // What is known of the village stands without the traders.
        }
    }

    private Optional<JsonObject> village(DialogueTarget target) {
        try {
            Optional<VillagePlacesPort> provider = Objects.requireNonNull(port.get(), "port");
            if (provider.isEmpty()) {
                return Optional.empty();
            }
            Optional<Village> village = provider.orElseThrow().villageOf(target.actorId());
            Optional<WorldPosition> here = position.apply(target.actorId());
            if (village.isEmpty() || here.isEmpty()) {
                return Optional.empty();
            }
            WorldPosition at = here.orElseThrow();
            return Optional.of(context(village.orElseThrow(), target.characterId(), at.worldId(), at.x(), at.y(), at.z()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /**
     * Words a trading trip for the trader that is on it. It is told that it is a travelling trader,
     * what it brought to sell and what its village asked for, the last in so many words even when
     * that is nothing: a trader on the test server told only that it had "come to trade for" its village
     * said it had come for bread, which was its own want and no errand of its trip.
     */
    static JsonObject trip(ResidentTravelPort.Trip trip) {
        String host = trip.host().orElse("another village");
        String home = trip.home().map(name -> name + ", your own village").orElse("your own village");
        JsonObject told = new JsonObject();
        told.addProperty("you_are", switch (trip.stage()) {
            case OUTBOUND -> "a travelling trader from " + home + ", setting out for " + host;
            case VISITING -> "a travelling trader from " + home + ", now in " + host;
            case RETURNING -> "a travelling trader on your way home to " + home + " from " + host;
        });
        if (!trip.carried().isEmpty()) {
            told.add("you_set_out_with_to_sell", array(trip.carried()));
        }
        if (trip.wanted().isEmpty()) {
            told.addProperty("your_village_asked_you_to_find", "nothing in particular");
        } else {
            told.add("your_village_asked_you_to_find", array(trip.wanted()));
        }
        return told;
    }

    /** Words the traders from elsewhere who are in a resident's village now. */
    static JsonArray visitors(List<ResidentTravelPort.Visitor> visitors) {
        JsonArray told = new JsonArray();
        for (ResidentTravelPort.Visitor visitor : visitors) {
            JsonObject one = new JsonObject();
            one.addProperty("name", visitor.name());
            one.addProperty("trade", visitor.trade());
            one.addProperty("from", visitor.from().orElse("another village"));
            if (!visitor.selling().isEmpty()) {
                // Without it a host took a baker who had come with logs for a seller of bread.
                one.add("brought_to_sell", array(visitor.selling()));
            }
            told.add(one);
        }
        return told;
    }

    private static JsonArray array(List<String> lines) {
        JsonArray array = new JsonArray();
        lines.forEach(array::add);
        return array;
    }

    /**
     * Words a village from one resident's point of view.
     *
     * @param characterId the resident, whose own homestead is worded {@code your home}
     * @param worldId the world the resident stands in
     */
    static JsonObject context(Village village, UUID characterId, UUID worldId, double x, double y, double z) {
        JsonObject context = new JsonObject();
        boolean sameWorld = village.worldId().equals(worldId);
        village.name().ifPresent(name -> context.addProperty("name", name));
        context.addProperty("you_are", village.contains(worldId, x, y, z) ? "in your village" : "away from your village");
        if (village.alarmed()) {
            context.addProperty("alarm", "raised: the village is under attack");
        }
        village.nearest().ifPresent(neighbour -> {
            // Measured between the two villages' centres, so it is said of the village, not of where the resident stands.
            JsonObject other = new JsonObject();
            neighbour.name().ifPresent(name -> other.addProperty("name", name));
            other.addProperty("paces_from_your_village", neighbour.paces());
            other.addProperty("toward", "the " + neighbour.direction());
            context.add("nearest_other_village", other);
        });
        if (!sameWorld) {
            return context;
        }
        List<Place> nearest = new ArrayList<>(village.places());
        nearest.sort(Comparator.comparingDouble(place -> distance(place, x, z)));
        JsonArray places = new JsonArray();
        nearest.stream().filter(place -> place.homeOf().filter(characterId::equals).isPresent()).findFirst()
                .ifPresent(home -> places.add(worded("your home", home, x, z)));
        nearest.stream().filter(place -> place.homeOf().filter(characterId::equals).isEmpty()).limit(MAX_PLACES)
                .forEach(place -> places.add(worded(place.label(), place, x, z)));
        context.add("places", places);
        return context;
    }

    /**
     * A resident's own word for a spot in its village's world, for a memory of something it saw
     * there: {@code by} the nearest known place within {@link #SPOT_BLOCKS} of it ("by the village
     * bell", "by Ada's home", its own homestead "by my home"), else {@code in the village} when the
     * village holds it, else empty. The spot is taken to be in the village's world.
     */
    public static Optional<String> spot(Village village, UUID characterId, double x, double y, double z) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(characterId, "characterId");
        Optional<Place> nearest = village.places().stream()
                .filter(place -> Math.abs(place.y() - y) <= SPOT_BLOCKS && distance(place, x, z) <= SPOT_BLOCKS)
                .min(Comparator.comparingDouble(place -> distance(place, x, z)));
        if (nearest.isPresent()) {
            Place place = nearest.orElseThrow();
            return Optional.of("by " + (place.homeOf().filter(characterId::equals).isPresent() ? "my home" : place.label()));
        }
        return village.contains(village.worldId(), x, y, z) ? Optional.of("in the village") : Optional.empty();
    }

    private static JsonObject worded(String label, Place place, double x, double z) {
        JsonObject entry = new JsonObject();
        entry.addProperty("what", label);
        long paces = Math.round(distance(place, x, z));
        if (paces < 3) {
            entry.addProperty("where", "right here");
        } else {
            entry.addProperty("paces_away", paces);
            // Minecraft's south is +z and east is +x; atan2 of (-dx, dz) is the yaw that faces the place.
            double yaw = Math.toDegrees(Math.atan2(-(place.x() - x), place.z() - z));
            entry.addProperty("toward", "the " + WINDS[Math.floorMod(Math.round(yaw / 45.0), 8)]);
        }
        return entry;
    }

    private static double distance(Place place, double x, double z) {
        return Math.hypot(place.x() - x, place.z() - z);
    }
}
