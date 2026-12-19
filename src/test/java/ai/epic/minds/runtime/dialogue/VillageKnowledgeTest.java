package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort.Place;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort.Village;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for how {@link VillageKnowledge} words a village from one resident's standpoint.
 *
 * <p>The village is hand-made around the origin; nothing is read from Villagers or Core. Compass
 * words follow Minecraft: north is negative z and east is positive x. It also covers what a
 * travelling trader and its hosts are told, from a hand-made {@link ResidentTravelPort}.
 */
final class VillageKnowledgeTest {
    private final UUID world = UUID.randomUUID();
    private final UUID self = UUID.randomUUID();
    private final UUID ada = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(UUID.randomUUID(), self, UUID.randomUUID(), UUID.randomUUID(),
            "Sam", "Bob");

    @Test
    void placesAreWordedByNamePacesAndCompassWithTheResidentsOwnHomeFirst() {
        Village village = new Village(world, 0, 64, 0, 48, 24, false, List.of(
                new Place("the village bell", 0, 64, -20, Optional.empty()),
                new Place("Ada's home", 10, 64, 10, Optional.of(ada)),
                new Place("Bob's home", -30, 64, 0, Optional.of(self)),
                new Place("a barrel", 1, 64, 1, Optional.empty())));

        JsonObject context = VillageKnowledge.context(village, self, world, 0, 64, 0);

        assertEquals("in your village", context.get("you_are").getAsString());
        assertFalse(context.has("alarm"));
        JsonArray places = context.getAsJsonArray("places");
        assertEquals("{\"what\":\"your home\",\"paces_away\":30,\"toward\":\"the west\"}", places.get(0).toString());
        assertEquals("{\"what\":\"a barrel\",\"where\":\"right here\"}", places.get(1).toString());
        assertEquals("{\"what\":\"Ada's home\",\"paces_away\":14,\"toward\":\"the south-east\"}", places.get(2).toString());
        assertEquals("{\"what\":\"the village bell\",\"paces_away\":20,\"toward\":\"the north\"}", places.get(3).toString());
        assertFalse(context.toString().contains(ada.toString()), "no identifier reaches the model");
    }

    @Test
    void onlyTheNearestPlacesAreListedAndAnAlarmOrBeingAwayIsSaid() {
        List<Place> many = new ArrayList<>();
        for (int index = 1; index <= 20; index++) {
            many.add(new Place("workstation " + index, index * 5, 64, 0, Optional.empty()));
        }
        many.add(new Place("Bob's home", 0, 64, 200, Optional.of(self)));
        Village village = new Village(world, 0, 64, 0, 48, 24, true, many);

        JsonObject context = VillageKnowledge.context(village, self, world, 0, 64, 100);

        assertEquals("away from your village", context.get("you_are").getAsString());
        assertEquals("raised: the village is under attack", context.get("alarm").getAsString());
        JsonArray places = context.getAsJsonArray("places");
        assertEquals(1 + VillageKnowledge.MAX_PLACES, places.size());
        assertEquals("your home", places.get(0).getAsJsonObject().get("what").getAsString());
        assertEquals("workstation 1", places.get(1).getAsJsonObject().get("what").getAsString());
        assertFalse(VillageKnowledge.context(village, self, UUID.randomUUID(), 0, 64, 0).has("places"),
                "a resident in another world is told no directions");
    }

    @Test
    void aVillagesNameAndItsNearestNeighbourAreToldOnceItsOwnerKnowsThem() {
        Village named = new Village(world, 0, 64, 0, 48, 24, false, List.of(), Optional.of("Pinewatch"),
                Optional.of(new VillagePlacesPort.Neighbour(Optional.of("Dry Creek"), 412, "south-east")));

        JsonObject context = VillageKnowledge.context(named, self, world, 0, 64, 0);

        assertEquals("Pinewatch", context.get("name").getAsString());
        assertEquals("{\"name\":\"Dry Creek\",\"paces_from_your_village\":412,\"toward\":\"the south-east\"}",
                context.get("nearest_other_village").toString());
        assertEquals("Pinewatch", VillageKnowledge.context(named, self, UUID.randomUUID(), 0, 64, 0).get("name")
                .getAsString(), "a resident in another world still knows what its village is called");

        Village unnamedNeighbour = new Village(world, 0, 64, 0, 48, 24, false, List.of(), Optional.empty(),
                Optional.of(new VillagePlacesPort.Neighbour(Optional.empty(), 90, "west")));
        JsonObject plain = VillageKnowledge.context(unnamedNeighbour, self, world, 0, 64, 0);
        assertFalse(plain.has("name"), "a village with no name yet is spoken of without one");
        assertEquals("{\"paces_from_your_village\":90,\"toward\":\"the west\"}",
                plain.get("nearest_other_village").toString());
        assertFalse(VillageKnowledge.context(new Village(world, 0, 64, 0, 48, 24, false, List.of()), self, world, 0, 64, 0)
                .has("nearest_other_village"), "no neighbour known is not said to be none");
    }

    @Test
    void aTraderIsToldItsTripAndItsHostsWhoHasComeEvenWhenNothingElseIsKnownOfTheVillage() {
        Village village = new Village(world, 0, 64, 0, 48, 24, false, List.of(), Optional.of("Wheatfield"), Optional.empty());
        WorldPosition here = new WorldPosition(world, "minecraft:overworld", 0, 64, 0, 0f, 0f);
        ResidentTravelPort travels = new ResidentTravelPort() {
            @Override
            public Optional<Trip> tripOf(UUID actorId) {
                return Optional.of(new Trip(Stage.VISITING, Optional.of("Pinehollow"), Optional.of("Wheatfield"),
                        List.of("64 oak log"), List.of("bucket")));
            }

            @Override
            public List<Visitor> visitorsWith(UUID actorId) {
                return List.of(new Visitor("Tom", "Merchant", Optional.of("Pinehollow"), List.of("64 oak log")),
                        new Visitor("Odo", "Trader", Optional.empty()));
            }
        };

        JsonObject known = new VillageKnowledge(() -> Optional.of(actor -> Optional.of(village)), () -> Optional.of(travels),
                actor -> Optional.of(here)).forTurn(target).orElseThrow();

        assertEquals("Wheatfield", known.get("name").getAsString(), "what is known of the village stands beside it");
        assertEquals("{\"you_are\":\"a travelling trader from Pinehollow, your own village, now in Wheatfield\","
                + "\"you_set_out_with_to_sell\":[\"64 oak log\"],\"your_village_asked_you_to_find\":[\"bucket\"]}",
                known.get("your_trading_trip").toString());
        assertEquals("[{\"name\":\"Tom\",\"trade\":\"Merchant\",\"from\":\"Pinehollow\",\"brought_to_sell\":[\"64 oak log\"]},"
                + "{\"name\":\"Odo\",\"trade\":\"Trader\",\"from\":\"another village\"}]",
                known.get("traders_visiting_your_village").toString());

        JsonObject farFromHome = new VillageKnowledge(Optional::empty, () -> Optional.of(travels), actor -> Optional.empty())
                .forTurn(target).orElseThrow();
        assertTrue(farFromHome.has("your_trading_trip") && !farFromHome.has("you_are"),
                "a trader whose home nobody stands in still knows its errand");
        assertEquals("{\"you_are\":\"a travelling trader from your own village, setting out for another village\","
                + "\"your_village_asked_you_to_find\":\"nothing in particular\"}", VillageKnowledge.trip(
                new ResidentTravelPort.Trip(ResidentTravelPort.Stage.OUTBOUND, Optional.empty(), Optional.empty(), List.of(),
                        List.of())).toString(), "an errand of nothing is said, so that none is made up");
        assertEquals("a travelling trader on your way home to Pinehollow, your own village from Wheatfield",
                VillageKnowledge.trip(new ResidentTravelPort.Trip(ResidentTravelPort.Stage.RETURNING,
                        Optional.of("Pinehollow"), Optional.of("Wheatfield"), List.of(), List.of())).get("you_are")
                        .getAsString());
    }

    @Test
    void aResidentWithNoTripAndNoVisitorsIsToldNothingOfTradersAndAFailedReadLeavesTheVillageStanding() {
        Village village = new Village(world, 0, 64, 0, 48, 24, false, List.of());
        WorldPosition here = new WorldPosition(world, "minecraft:overworld", 0, 64, 0, 0f, 0f);
        ResidentTravelPort nobody = new ResidentTravelPort() {
            @Override
            public Optional<Trip> tripOf(UUID actorId) {
                return Optional.empty();
            }

            @Override
            public List<Visitor> visitorsWith(UUID actorId) {
                return List.of();
            }
        };

        JsonObject quiet = new VillageKnowledge(() -> Optional.of(actor -> Optional.of(village)), () -> Optional.of(nobody),
                actor -> Optional.of(here)).forTurn(target).orElseThrow();
        assertFalse(quiet.has("your_trading_trip") || quiet.has("traders_visiting_your_village"));
        assertTrue(new VillageKnowledge(Optional::empty, () -> Optional.of(nobody), actor -> Optional.of(here))
                .forTurn(target).isEmpty(), "nothing known is still no entry");
        assertEquals("in your village", new VillageKnowledge(() -> Optional.of(actor -> Optional.of(village)),
                () -> { throw new IllegalStateException("private"); }, actor -> Optional.of(here))
                .forTurn(target).orElseThrow().get("you_are").getAsString());
    }

    @Test
    void aSpotIsWordedByTheNearestKnownPlaceElseAsInTheVillageElseNotAtAll() {
        Village village = new Village(world, 0, 64, 0, 48, 24, false, List.of(
                new Place("the village bell", 0, 64, -20, Optional.empty()),
                new Place("Ada's home", 10, 64, 10, Optional.of(ada)),
                new Place("Bob's home", -30, 64, 0, Optional.of(self))));

        assertEquals(Optional.of("by the village bell"), VillageKnowledge.spot(village, self, 3, 66, -24));
        assertEquals(Optional.of("by my home"), VillageKnowledge.spot(village, self, -28, 64, 4));
        assertEquals(Optional.of("by Bob's home"), VillageKnowledge.spot(village, ada, -28, 64, 4),
                "another resident's home keeps its owner's name");
        assertEquals(Optional.of("in the village"), VillageKnowledge.spot(village, self, 30, 64, -30));
        assertEquals(Optional.of("in the village"), VillageKnowledge.spot(village, self, 3, 80, -24),
                "a place far above or below the spot is not by it");
        assertEquals(Optional.empty(), VillageKnowledge.spot(village, self, 200, 64, 0), "beyond the village it has no word");
    }

    @Test
    void withoutAPortAVillageOrABodyPositionTheResidentIsToldNothing() {
        Village village = new Village(world, 0, 64, 0, 48, 24, false, List.of());
        WorldPosition here = new WorldPosition(world, "minecraft:overworld", 0, 64, 0, 0f, 0f);

        assertTrue(VillageKnowledge.none().forTurn(target).isEmpty());
        assertTrue(new VillageKnowledge(() -> Optional.of(actor -> Optional.empty()), actor -> Optional.of(here))
                .forTurn(target).isEmpty());
        assertTrue(new VillageKnowledge(() -> Optional.of(actor -> Optional.of(village)), actor -> Optional.empty())
                .forTurn(target).isEmpty());
        assertTrue(new VillageKnowledge(() -> { throw new IllegalStateException("private"); }, actor -> Optional.of(here))
                .forTurn(target).isEmpty());
        assertEquals("in your village", new VillageKnowledge(() -> Optional.of(actor -> {
            assertEquals(target.actorId(), actor);
            return Optional.of(village);
        }), actor -> Optional.of(here)).forTurn(target).orElseThrow().get("you_are").getAsString());
    }
}
