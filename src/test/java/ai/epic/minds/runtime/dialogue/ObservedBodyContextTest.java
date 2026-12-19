package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.LandmarkEvidence;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.perception.WorldWeather;
import ai.epic.core.api.state.ActorPose;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorHearingLog;
import ai.epic.minds.core.ActorSurroundings;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of the {@code observed_now} projection from Core evidence.
 *
 * <p>Core snapshots are mocked or built from public records; nothing live is read.
 */
final class ObservedBodyContextTest {
    private final ActorId actorId = ActorId.random();
    private final UUID world = UUID.randomUUID();
    private final UUID sam = UUID.randomUUID();
    private final ActorContext core = mock(ActorContext.class);
    private final PhysicalStateSnapshot physical = mock(PhysicalStateSnapshot.class);

    @BeforeEach
    void bodyAtTheOrigin() {
        when(core.actor()).thenReturn(mock(ActorSnapshot.class));
        when(core.physical()).thenReturn(ApiResult.success(physical));
        HungerSnapshot hunger = mock(HungerSnapshot.class);
        when(hunger.foodLevel()).thenReturn(7);
        when(core.hunger()).thenReturn(ApiResult.success(hunger));
        when(physical.position()).thenReturn(at(0, 0));
        when(physical.pose()).thenReturn(ActorPose.STANDING);
        when(physical.health()).thenReturn(8.04);
        when(physical.maximumHealth()).thenReturn(20.0);
        when(physical.effects()).thenReturn(List.of());
        when(physical.capturedTick()).thenReturn(2_000L);
        when(physical.capturedAt()).thenReturn(Instant.EPOCH);
    }

    @Test
    void shallowWaterIsNotDryFeetJustBecauseTheEyesAreAboveWaterInADesert() {
        when(physical.medium()).thenReturn(ai.epic.core.api.state.MovementMedium.SHALLOW_WATER);
        when(physical.underwater()).thenReturn(false);
        when(physical.grounded()).thenReturn(true);
        when(physical.velocityY()).thenReturn(-0.0784);
        JsonObject body = ObservedBodyContext.of(core, ApiResult.success(surroundings("minecraft:desert")));
        JsonObject condition = body.getAsJsonObject("condition");
        assertTrue(condition.has("movement_medium"), "The available native medium must survive projection");
        assertEquals("shallow water", condition.get("movement_medium").getAsString());
        assertFalse(condition.get("eyes_underwater").getAsBoolean());
        assertFalse(condition.has("underwater"), "The old ambiguous key must not imply dry feet");
        assertTrue(condition.get("grounded").getAsBoolean());
        assertEquals(-0.0784, condition.getAsJsonObject("instantaneous_velocity_blocks_per_tick").get("y").getAsDouble());
        var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(actorId.value(), UUID.randomUUID());
        var resident = new ai.epic.minds.runtime.villagers.VillagerMindContext(actorId.value(), binding.memoryIdentity(),
                "Opal", "carpenter", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_captured");
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), sam, "InterfaceAccount",
                "Why are you standing in that fountain?", List.of(), List.of());
        var request = PlayerDialogueGrounding.ground(prompt, resident, body);
        assertTrue(request.context().contains("shallow water"));
        assertTrue(request.instruction().contains("A biome is not the block under your feet"));
        assertFalse(request.context().contains("InterfaceAccount"));
    }

    @Test
    void crawlingAndInstantaneousVelocityNeverInventContactCauseOrStillnessDuration() {
        when(physical.pose()).thenReturn(ActorPose.CRAWLING);
        when(physical.medium()).thenReturn(ai.epic.core.api.state.MovementMedium.OTHER);
        JsonObject body = ObservedBodyContext.of(core, ApiResult.success(surroundings()));
        assertEquals("crawling", body.getAsJsonObject("condition").get("pose").getAsString());
        assertTrue(body.has("body_place"), "Missing exact cell/contact facts must be explicit, not dry-ground defaults");
        JsonObject place = body.getAsJsonObject("body_place");
        assertTrue(place.has("unknown"), "Without atomic evidence no support or fluid facts are invented");
        assertTrue(body.getAsJsonObject("condition").getAsJsonObject("stillness_duration").has("unknown"));
        assertTrue(body.getAsJsonObject("condition").getAsJsonObject("movement_medium").has("unknown"));
    }

    @Test
    void actualTypedWorkIsProgressWithoutIdsRecipeOrCompletionClaims() {
        String[] fields = {"craft_in_progress", "entity_interaction_in_progress", "exchange_in_progress",
                "portal_travel_in_progress"};
        UUID request = UUID.randomUUID();
        for (int active = 0; active <= fields.length; active++) {
            ActorActivity activity = new ActorActivity(actorId, Optional.empty(), Optional.empty(), Optional.empty(),
                    Optional.empty(), false, Optional.empty(), false, Optional.empty(), Optional.empty(),
                    active == 1 ? Optional.of(new ai.epic.core.api.control.ControlRequestId(request)) : Optional.empty(),
                    active == 0 ? Optional.of(new ai.epic.core.api.inventory.CraftRequestId(request)) : Optional.empty(),
                    active == 2 ? List.of(new ai.epic.core.api.trade.ExchangeRequestId(request)) : List.of(),
                    active == 3 ? Optional.of(new ai.epic.core.api.portal.PortalTraversalRequestId(request)) : Optional.empty(),
                    2_000, Instant.EPOCH);
            var base = surroundings();
            var capture = new ActorSurroundings(actorId, base.environment(), base.scene(), ApiResult.success(activity),
                    base.vehicleTrip(), base.inventory(), base.landmarks(), base.heard());
            JsonObject fact = ObservedBodyContext.of(core, ApiResult.success(capture)).getAsJsonObject("activity");
            for (int field = 0; field < fields.length; field++) {
                assertEquals(field == active, fact.get(fields[field]).getAsBoolean());
            }
            assertEquals(active == fields.length, fact.get("idle").getAsBoolean());
            assertFalse(fact.toString().contains(request.toString()));
            assertFalse(fact.toString().contains("recipe"));
            assertFalse(fact.toString().contains("completed"));
        }
    }

    @Test
    void actualBoatRidingIsNavigationWithLiteralTripPhaseRatherThanAnInventedWalk() {
        var base = surroundings();
        var trip = new ai.epic.core.api.navigation.VehicleTripSnapshot(actorId,
                ai.epic.core.api.navigation.NavigationRequestId.random(), UUID.randomUUID(), UUID.randomUUID(),
                ai.epic.core.api.navigation.VehicleTravelKind.BOAT, ai.epic.core.api.navigation.VehicleTripPhase.RIDING,
                new WorldPosition(world, "minecraft:overworld", 1, 64, 2, 0, 0), Optional.empty(), Optional.empty(),
                Optional.empty(), ai.epic.core.api.navigation.VehicleTravelGrant.none(), 2000);
        var capture = new ActorSurroundings(actorId, base.environment(), base.scene(), base.activity(),
                ApiResult.success(trip), base.inventory(), base.landmarks(), base.heard());
        var doing = ObservedBodyContext.of(core, ApiResult.success(capture)).getAsJsonObject("activity");
        assertTrue(doing.get("navigation_in_progress").getAsBoolean());
        assertFalse(doing.has("walking_somewhere"));
        assertEquals("riding", doing.getAsJsonObject("vehicle_trip").get("phase").getAsString());
        assertFalse(doing.toString().contains(trip.vehicleEntityId().toString()));
    }

    @Test
    void aBiomeCoreCouldNotNameAddsNothing() {
        JsonObject unknown = ObservedBodyContext.of(core, ApiResult.success(surroundings(EnvironmentSnapshot.UNKNOWN_BIOME)));
        assertFalse(unknown.getAsJsonObject("environment").has("kind_of_country"));
    }

    @Test
    void sensesBecomePlainBoundedFacts() {
        JsonObject body = ObservedBodyContext.of(core, ApiResult.success(surroundings()));

        assertEquals(2_000, body.get("captured_tick").getAsLong());
        assertEquals(8.0, body.getAsJsonObject("condition").get("health").getAsDouble());
        assertEquals(7, body.getAsJsonObject("hunger").get("food_level").getAsInt());
        JsonObject environment = body.getAsJsonObject("environment");
        assertTrue(environment.get("what_you_know_of_this_realm").getAsString().contains("in the Overworld now"));
        assertFalse(environment.get("what_you_know_of_this_realm").getAsString().contains("minecraft:"));
        assertEquals("night", environment.get("time_of_day").getAsString());
        assertEquals("precipitation", environment.get("weather").getAsString());
        assertTrue(environment.get("rain_falling_on_me").getAsBoolean());
        assertEquals("old growth pine taiga", environment.get("kind_of_country").getAsString(),
                "the biome at its feet, in words");
        JsonObject carrying = body.getAsJsonObject("carrying");
        assertFalse(carrying.has("in_hand"), "An inventory snapshot is not atomic native held-state evidence");
        assertEquals("wheat", carrying.getAsJsonArray("items").get(0).getAsJsonObject().get("item").getAsString());
        JsonArray sees = body.getAsJsonArray("sees");
        assertEquals("player", sees.get(0).getAsJsonObject().get("what").getAsString());
        assertFalse(sees.get(0).getAsJsonObject().has("name"), "a player has no nametag");
        assertEquals(3.0, sees.get(0).getAsJsonObject().get("distance_blocks").getAsDouble());
        assertTrue(sees.get(1).getAsJsonObject().get("hostile").getAsBoolean());
        assertEquals("Quentin", sees.get(2).getAsJsonObject().get("name").getAsString());
        assertEquals("villager", sees.get(2).getAsJsonObject().get("what").getAsString(),
                "another resident is a villager to this one, never the mannequin Core embodies it as");
        assertFalse(body.toString().contains("mannequin"));
        assertEquals("bell", body.getAsJsonArray("remembered_places").get(0).getAsJsonObject().get("what").getAsString());
        JsonObject heard = body.getAsJsonArray("heard_last_minute").get(0).getAsJsonObject();
        assertEquals("footsteps", heard.get("sound").getAsString());
        assertEquals("a stranger", heard.get("from").getAsString());
        assertFalse(body.toString().contains("Sam"), "the account name is nowhere in what the body senses");
        assertEquals(5, heard.get("seconds_ago").getAsLong());
        assertEquals(3, heard.get("times").getAsInt());
        assertTrue(body.getAsJsonObject("activity").get("navigation_in_progress").getAsBoolean());
    }

    @Test
    void failedReadsAreUnknownNeverEmpty() {
        when(core.physical()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        JsonObject body = ObservedBodyContext.of(core,
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Off thread."));

        assertEquals("unbound", body.getAsJsonObject("condition").get("unknown").getAsString());
        assertEquals("server_thread_required", body.getAsJsonObject("surroundings").get("unknown").getAsString());
        assertFalse(body.has("captured_tick"));
        assertFalse(body.has("sees"));
    }

    @Test
    void keysReadAsWordsAndDayTimeAsPhases() {
        assertEquals("iron sword", ObservedBodyContext.words("minecraft:iron_sword"));
        assertEquals("threat flight", ObservedBodyContext.words("THREAT_FLIGHT"));
        assertEquals("dawn", ObservedBodyContext.timeOfDay(0));
        assertEquals("morning", ObservedBodyContext.timeOfDay(3_000));
        assertEquals("afternoon", ObservedBodyContext.timeOfDay(9_000));
        assertEquals("dusk", ObservedBodyContext.timeOfDay(12_000));
        assertEquals("night", ObservedBodyContext.timeOfDay(18_000 + 24_000));
    }

    @Test
    void aPlayerIsCalledOnlyWhatTheyToldTheCharacterAndTheOneItSpeaksWithIsMarked() {
        JsonObject known = ObservedBodyContext.of(core, ApiResult.success(surroundings()),
                new ObservedBodyContext.PlayerNames(Optional.of(sam), Map.of(sam, "Garrick")));
        JsonObject player = known.getAsJsonArray("sees").get(0).getAsJsonObject();
        assertEquals("Garrick", player.get("name").getAsString());
        assertTrue(player.get("the_one_you_are_talking_with").getAsBoolean());
        assertEquals("Garrick", known.getAsJsonArray("heard_last_minute").get(0).getAsJsonObject().get("from").getAsString());

        JsonObject nameless = ObservedBodyContext.of(core, ApiResult.success(surroundings()),
                new ObservedBodyContext.PlayerNames(Optional.of(sam), Map.of()));
        JsonObject stranger = nameless.getAsJsonArray("sees").get(0).getAsJsonObject();
        assertFalse(stranger.has("name"));
        assertTrue(stranger.get("the_one_you_are_talking_with").getAsBoolean());
        assertEquals("the one you are talking with",
                nameless.getAsJsonArray("heard_last_minute").get(0).getAsJsonObject().get("from").getAsString());
        assertEquals("Quentin", nameless.getAsJsonArray("sees").get(2).getAsJsonObject().get("name").getAsString(),
                "a neighbour keeps the name the village knows");
        assertFalse(known.toString().contains("Sam"));
        assertFalse(nameless.toString().contains("Sam"));
    }

    @Test
    void actualSightQualifiedHandAndArmorTypesReachThePromptWithoutPrivateCounts() {
        Map<String, String> traits = new java.util.HashMap<>();
        traits.put("visible_equipment", "types_only_counts_unknown");
        traits.put("visible_main_hand", "minecraft:wheat_seeds");
        traits.put("visible_off_hand", "minecraft:air");
        traits.put("visible_head", "minecraft:iron_helmet");
        traits.put("visible_chest", "minecraft:air");
        traits.put("visible_legs", "minecraft:air");
        traits.put("visible_feet", "minecraft:air");
        traits.put("hotbar", "minecraft:dragon_egg:3");
        traits.put("visible_main_hand_count", "64");
        var observed = observedWithPlayerTraits(traits);
        var equipment = observed.getAsJsonArray("sees").get(0).getAsJsonObject().getAsJsonObject("visible_equipment");
        assertTrue(equipment.has("main_hand"), "Sight-qualified visible material types must survive projection");
        assertEquals("wheat seeds", equipment.get("main_hand").getAsString());
        assertEquals("empty", equipment.get("off_hand").getAsString());
        assertEquals("iron helmet", equipment.get("head").getAsString());
        assertEquals("unknown", equipment.get("stack_counts").getAsString());
        assertFalse(equipment.toString().contains("64") || equipment.toString().contains("dragon"));
    }

    @Test
    void hiddenPlayerTraitsCannotChangeBuiltDialogueOrConversationMemoryRequests() {
        var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(actorId.value(), UUID.randomUUID());
        var resident = new ai.epic.minds.runtime.villagers.VillagerMindContext(actorId.value(), binding.memoryIdentity(),
                "Opal", "carpenter", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_read",
                "Carpenter", List.of(), new ai.epic.minds.runtime.villagers.VillagerMindContext.Wishlist(ApiOutcome.SUCCESS,
                "ok", List.of(new ai.epic.minds.runtime.villagers.VillagerMindContext.Wish(true, "FOOD",
                List.of("minecraft:bread"), 4, 0, "food for the resident"))), Optional.empty(),
                ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), sam, "PrivateAccount",
                "What can you see?", List.of(), List.of());
        var firstPrivate = VisiblePlayerEquipmentTest.equipment();
        firstPrivate.putAll(Map.of(
                "living", "true", "hotbar", "minecraft:dragon_egg:3", "backpack", "minecraft:nether_star:9"));
        var first = PlayerDialogueGrounding.ground(prompt, resident, observedWithPlayerTraits(firstPrivate));
        var secondPrivate = VisiblePlayerEquipmentTest.equipment();
        secondPrivate.putAll(Map.of(
                "living", "true", "hotbar", "minecraft:bread:12", "backpack", "minecraft:diamond:64"));
        var second = PlayerDialogueGrounding.ground(prompt, resident, observedWithPlayerTraits(secondPrivate));
        assertEquals(first, second, "Changing only private pockets must not change any provider input");
        String wire = first.instruction() + first.context() + first.setting() + first.input() + first.history();
        assertFalse(wire.contains("dragon egg") || wire.contains("nether star") || wire.contains("PrivateAccount"));
        assertTrue(first.setting().contains("bread"), "The resident's real food wish is not a player possession");
        assertTrue(first.context().contains("wheat seeds"), "Actually visible player held types remain visible");
        assertTrue(first.context().contains("wheat"), "The resident's own carried inventory remains its own evidence");
        var target = new DialogueTarget(actorId.value(), binding.memoryIdentity(), UUID.randomUUID(), sam,
                "PrivateAccount", "Opal");
        var turn = new PublishedDialogue(prompt.turnId(), actorId.value(), binding.memoryIdentity(), sam,
                "PrivateAccount", prompt.input(), "I need bread, but I cannot see inside your pockets.", Instant.EPOCH);
        var remembered = ConversationMemoryPrompt.request(target, List.of(turn));
        assertFalse((remembered.instruction() + remembered.input() + remembered.context())
                .contains("dragon_egg"));
        assertFalse(remembered.input().contains("nether_star") || remembered.input().contains("PrivateAccount"));
    }

    @Test
    void aDirectAnswerCanStillDistinguishBothHandsAndSpeakSeparatelyOfAReportedItem() {
        var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(actorId.value(), UUID.randomUUID());
        var resident = new ai.epic.minds.runtime.villagers.VillagerMindContext(actorId.value(), binding.memoryIdentity(),
                "Opal", "carpenter", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "unknown");
        var traits = VisiblePlayerEquipmentTest.equipment();
        traits.put("visible_off_hand", "minecraft:shears");
        traits.put("backpack", "minecraft:diamond");
        var recollected = new PublishedDialogue(UUID.randomUUID(), actorId.value(), binding.memoryIdentity(), sam,
                "Interface", "I left my axe at home.", "A good place to keep it.", Instant.EPOCH);
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), sam, "Interface",
                "Which hand has the shears, and what did I say I left at home?", List.of(), List.of(recollected));
        var request = PlayerDialogueGrounding.ground(prompt, resident, observedWithPlayerTraits(traits));
        var senses = com.google.gson.JsonParser.parseString(request.context()).getAsJsonObject().getAsJsonObject("you_sense");
        var gear = senses.getAsJsonArray("sees").get(0).getAsJsonObject().getAsJsonObject("visible_equipment");
        assertEquals("wheat seeds", gear.get("main_hand").getAsString());
        assertEquals("shears", gear.get("off_hand").getAsString());
        assertFalse(gear.toString().contains("axe"));
        assertFalse(request.context().contains("diamond"));
        assertTrue(request.history().getFirst().content().contains("I left my axe at home."));
        assertTrue(request.instruction().contains("just name the thing"));
        assertTrue(request.instruction().contains("Distinguish hands when they ask which hand"));
        assertTrue(request.instruction().contains("Ordinary sights are background"));
        assertTrue(request.instruction().contains("Main and off hand alone leave left and right unknown"));
    }

    @Test
    void identifyingHeldItemsKeepsBothTypesButDoesNotNarrateTheirSlots() {
        var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(actorId.value(), UUID.randomUUID());
        var resident = new ai.epic.minds.runtime.villagers.VillagerMindContext(actorId.value(), binding.memoryIdentity(),
                "Opal", "carpenter", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "unknown");
        var traits = VisiblePlayerEquipmentTest.equipment();
        for (String off : List.of("minecraft:shears", "minecraft:air")) {
            traits.put("visible_off_hand", off);
            for (String input : List.of("What is this?", "What can you see in my hand, and what did I leave at home?")) {
                var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), sam, "Interface", input, List.of(), List.of());
                var request = PlayerDialogueGrounding.ground(prompt, resident, observedWithPlayerTraits(traits));
                var gear = com.google.gson.JsonParser.parseString(request.context()).getAsJsonObject()
                        .getAsJsonObject("you_sense").getAsJsonArray("sees").get(0).getAsJsonObject().getAsJsonObject("visible_equipment");
                assertFalse(gear.has("main_hand") || gear.has("off_hand"));
                assertEquals("unknown", gear.get("stack_counts").getAsString());
                assertEquals("wheat seeds", gear.getAsJsonArray("holding").get(0).getAsString());
                assertEquals(off.endsWith("air") ? 1 : 2, gear.getAsJsonArray("holding").size());
            }
        }
    }

    @Test
    void aBarePracticalDemonstrativeCanPointOnlyToOneFreshHeldTypeOfTheAddressedVisitor() {
        var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(actorId.value(), UUID.randomUUID());
        var resident = new ai.epic.minds.runtime.villagers.VillagerMindContext(actorId.value(), binding.memoryIdentity(),
                "Opal", "carpenter", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "unknown");
        String key = "what_the_visitor_is_likely_asking_about_using";
        String input = "Think this stuff would do for filling a rut by my gate?";
        var traits = VisiblePlayerEquipmentTest.equipment();
        java.util.function.BiFunction<String, JsonObject, JsonObject> request = (words, observed) -> {
            var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), sam, "Interface", words, List.of(), List.of());
            return com.google.gson.JsonParser.parseString(PlayerDialogueGrounding.ground(prompt, resident, observed).context()).getAsJsonObject();
        };
        var one = observedWithPlayerTraits(traits);
        assertEquals("wheat seeds", request.apply(input, one).get(key).getAsString());
        assertEquals("wheat seeds", request.apply("Could I use this for planting?", one).get(key).getAsString());
        assertFalse(request.apply("Could this axe work for planting?", one).has(key));
        assertFalse(request.apply("Could this work or should I try a hoe?", one).has(key));
        one.getAsJsonArray("sees").get(0).getAsJsonObject().remove("the_one_you_are_talking_with");
        assertFalse(request.apply(input, one).has(key));
        traits.put("visible_off_hand", "minecraft:axe");
        assertFalse(request.apply(input, observedWithPlayerTraits(traits)).has(key));
        traits.put("visible_off_hand", "minecraft:air");
        traits.put("visible_main_hand", "minecraft:air");
        assertFalse(request.apply(input, observedWithPlayerTraits(traits)).has(key));
        traits.remove("visible_off_hand");
        assertFalse(request.apply(input, observedWithPlayerTraits(traits)).has(key));
    }

    private JsonObject observedWithPlayerTraits(Map<String, String> traits) {
        ActorSurroundings original = surroundings();
        PerceptionSnapshot scene = mock(PerceptionSnapshot.class);
        when(scene.actorId()).thenReturn(actorId);
        when(scene.capturedTick()).thenReturn(2_000L);
        when(scene.staleAfterTick()).thenReturn(2_020L);
        when(scene.entities()).thenReturn(List.of(new VisibleEntityFact(sam, Optional.empty(), "minecraft:player",
                at(3, 0), Optional.of("PrivateAccount"), traits, false)));
        var modified = new ActorSurroundings(actorId, original.environment(), ApiResult.success(scene),
                original.activity(), original.vehicleTrip(), original.inventory(), original.landmarks(), original.heard());
        return ObservedBodyContext.of(core, ApiResult.success(modified),
                new ObservedBodyContext.PlayerNames(Optional.of(sam), Map.of()));
    }

    private ActorSurroundings surroundings() {
        return surroundings("minecraft:old_growth_pine_taiga");
    }

    private ActorSurroundings surroundings(String biome) {
        EnvironmentSnapshot environment = mock(EnvironmentSnapshot.class);
        when(environment.actorId()).thenReturn(actorId);
        when(environment.dimensionKey()).thenReturn("minecraft:overworld");
        when(environment.worldTime()).thenReturn(18_000L);
        when(environment.weather()).thenReturn(WorldWeather.PRECIPITATION);
        when(environment.localPrecipitation()).thenReturn(true);
        when(environment.biomeKey()).thenReturn(biome);
        PerceptionSnapshot scene = mock(PerceptionSnapshot.class);
        when(scene.actorId()).thenReturn(actorId);
        when(scene.entities()).thenReturn(List.of(
                new VisibleEntityFact(sam, Optional.empty(), "minecraft:player", at(3, 0), Optional.of("Sam"),
                        Map.of("living", "true"), false),
                new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), "minecraft:zombie", at(0, 8),
                        Optional.empty(), Map.of("hostile", "true"), false),
                new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), "minecraft:mannequin", at(0, 9),
                        Optional.of("Quentin"), Map.of("living", "true"), false)));
        ActorActivity activity = mock(ActorActivity.class);
        when(activity.actorId()).thenReturn(actorId);
        when(activity.navigation()).thenReturn(Optional.of(mock(ai.epic.core.api.navigation.NavigationRequestId.class)));
        InventorySnapshot inventory = mock(InventorySnapshot.class);
        when(inventory.actorId()).thenReturn(actorId);
        when(inventory.equipment()).thenReturn(Map.of(EquipmentSlot.MAIN_HAND, item("minecraft:iron_sword", 1)));
        Map<ItemKey, Integer> counts = new LinkedHashMap<>();
        counts.put(new ItemKey("minecraft:bread"), 3);
        counts.put(new ItemKey("minecraft:wheat"), 40);
        when(inventory.aggregateCounts()).thenReturn(counts);
        when(inventory.detailsComplete()).thenReturn(true);
        LandmarkEvidence bell = new LandmarkEvidence("minecraft:bell", at(5, 5), 1.0, "seen", Instant.EPOCH);
        ActorHearingLog.Heard steps = new ActorHearingLog.Heard("footsteps", Optional.of(sam), 3.0, 3, 1_900,
                Instant.EPOCH);
        return new ActorSurroundings(actorId, ApiResult.success(environment), ApiResult.success(scene),
                ApiResult.success(activity), ApiResult.failure(ApiOutcome.NOT_FOUND, "no_trip", "No active trip."), ApiResult.success(inventory), ApiResult.success(List.of(bell)),
                List.of(steps));
    }

    private static ItemStackSnapshot item(String key, int amount) {
        return new ItemStackSnapshot(new ItemKey(key), amount, 64, OptionalInt.empty(), OptionalInt.empty(), false,
                Map.of(), true, Optional.empty(), Optional.empty(), Map.of());
    }

    private WorldPosition at(double x, double z) {
        return new WorldPosition(world, "minecraft:overworld", x, 64, z, 0, 0);
    }
}
