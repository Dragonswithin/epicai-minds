package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorActivity;
import ai.epic.core.api.inventory.EquipmentSlot;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ItemStackSnapshot;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.LandmarkEvidence;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StatusEffectSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorHearingLog;
import ai.epic.minds.core.ActorSurroundings;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Projects Core's evidence about a resident's own body into the dialogue prompt's
 * {@code observed_now} block: condition, hunger, surroundings (the hour, the weather and the kind
 * of country it stands in, which is its biome in words), current activity, what it
 * carries, what it sees, places it remembers and what it heard.
 *
 * <p>This pure owner reads no live service. {@code ActorMindService} captures its inputs on the
 * server thread immediately before grounding a dialogue turn, and {@code DetachedMind} as a talk
 * between residents starts. Every list is bounded, with seen
 * entities and landmarks nearest first, items largest first and sounds newest first, so the block stays a few thousand characters: at most
 * {@value #MAX_SEEN} seen entities, {@value #MAX_ITEMS} carried item kinds, {@value #MAX_EFFECTS}
 * effects, {@value #MAX_LANDMARKS} landmarks and {@value #MAX_HEARD} sounds. A section whose Core
 * read failed is {@code {"unknown": "<code>"}}, never an empty or default value. Keys are shortened
 * to plain words ({@code minecraft:iron_sword} becomes {@code iron sword}), and the mannequin body
 * Core gives every actor reads as {@code villager}, which is what it is to a resident. A heard sound or recent
 * damage names its source only when the scene shows that entity now; positions and coordinates
 * become distances in blocks.
 *
 * <p>A player has no nametag here. Core's name for a player's body is the
 * account name, and it is never copied: {@link PlayerNames} says what this character calls each
 * player, which is the name that player gave it, and a player it has no name for is seen as a
 * player and nothing more, or as a stranger where a source has to be named. The player it is
 * speaking with is marked as that. Other entities keep the names Core shows, a neighbour's
 * among them.
 */
public final class ObservedBodyContext {
    static final int MAX_SEEN = 10;
    static final int MAX_ITEMS = 10;
    static final int MAX_EFFECTS = 8;
    static final int MAX_LANDMARKS = 8;
    static final int MAX_HEARD = 8;

    private ObservedBodyContext() {
    }

    /** Builds the block from one capture; {@code surroundings} may be a failed read. */
    public static JsonObject of(ActorContext core, ApiResult<ActorSurroundings> surroundings) {
        return of(core, surroundings, PlayerNames.NOBODY);
    }

    /**
     * What a character calls the players it can see: the one it is speaking with, and the names
     * players have given it.
     *
     * @param speakingWith the player it is in conversation with, if any
     * @param given the name each player gave it, by player UUID
     */
    public record PlayerNames(Optional<UUID> speakingWith, Map<UUID, String> given) {
        /** A character in no conversation that has been given no names. */
        public static final PlayerNames NOBODY = new PlayerNames(Optional.empty(), Map.of());

        public PlayerNames {
            Objects.requireNonNull(speakingWith, "speakingWith");
            given = Map.copyOf(given);
        }
    }

    /** As {@link #of(ActorContext, ApiResult)}, naming each player only as this character knows them. */
    public static JsonObject of(ActorContext core, ApiResult<ActorSurroundings> surroundings, PlayerNames players) {
        Objects.requireNonNull(core, "core");
        Objects.requireNonNull(surroundings, "surroundings");
        Objects.requireNonNull(players, "players");
        JsonObject body = new JsonObject();
        body.addProperty("body_subject", "you, the resident speaking");
        Optional<Long> tick = core.physical().value().map(PhysicalStateSnapshot::capturedTick)
                .or(() -> surroundings.value().flatMap(value -> value.environment().value())
                        .map(EnvironmentSnapshot::capturedTick));
        tick.ifPresent(value -> body.addProperty("captured_tick", value));
        Optional<WorldPosition> here = core.physical().value().map(PhysicalStateSnapshot::position);
        Map<UUID, String> visibleNames = new HashMap<>();
        surroundings.value().flatMap(value -> value.scene().value()).ifPresent(scene -> scene.entities()
                .forEach(entity -> visibleNames.put(entity.entityId(), name(entity, players))));
        body.add("condition", section(core.physical(), physical -> condition(physical, visibleNames)));
        body.add("body_place", BodyPlaceContext.of(core.bodyEvidence()));
        body.add("hunger", section(core.hunger(), ObservedBodyContext::hunger));
        if (!surroundings.succeeded()) {
            body.add("surroundings", unknown(surroundings.code()));
            return body;
        }
        ActorSurroundings sensed = surroundings.value().orElseThrow();
        body.add("environment", section(sensed.environment(), ObservedBodyContext::environment));
        body.add("activity", section(sensed.activity(), activity -> activity(activity, sensed.vehicleTrip())));
        body.add("carrying", section(sensed.inventory(), ObservedBodyContext::carrying));
        body.add("sees", section(sensed.scene(), scene -> seen(scene, here, players, tick)));
        body.add("remembered_places", section(sensed.landmarks(), landmarks -> places(landmarks, here)));
        body.add("heard_last_minute", heard(sensed.heard(), visibleNames, tick));
        return body;
    }

    private static JsonObject condition(PhysicalStateSnapshot physical, Map<UUID, String> visibleNames) {
        JsonObject condition = new JsonObject();
        condition.addProperty("health", round(physical.health()));
        condition.addProperty("max_health", round(physical.maximumHealth()));
        if (physical.pose() == ai.epic.core.api.state.ActorPose.OTHER) {
            condition.add("pose", unknown("provider_pose_not_represented"));
        } else {
            condition.addProperty("pose", words(physical.pose().name()));
        }
        if (physical.medium() == null || physical.medium() == ai.epic.core.api.state.MovementMedium.OTHER) {
            condition.add("movement_medium", unknown("provider_medium_not_represented"));
        } else {
            condition.addProperty("movement_medium", words(physical.medium().name()));
        }
        condition.addProperty("grounded", physical.grounded());
        JsonObject velocity = new JsonObject();
        velocity.addProperty("x", physical.velocityX()); velocity.addProperty("y", physical.velocityY());
        velocity.addProperty("z", physical.velocityZ());
        condition.add("instantaneous_velocity_blocks_per_tick", velocity);
        condition.add("movement_progress", unknown("not_observed_over_time"));
        condition.add("stillness_duration", unknown("not_observed_over_time"));
        condition.add("stuck_state", unknown("not_established_by_this_capture"));
        condition.addProperty("on_fire", physical.onFire());
        condition.addProperty("freezing", physical.freezing());
        condition.addProperty("eyes_underwater", physical.underwater());
        condition.addProperty("short_of_air", physical.maximumAirTicks() > 0
                && physical.airTicks() < physical.maximumAirTicks() / 3);
        condition.addProperty("riding", physical.vehicleEntityId().isPresent());
        JsonArray effects = new JsonArray();
        physical.effects().stream().limit(MAX_EFFECTS).map(StatusEffectSnapshot::effectKey)
                .map(ObservedBodyContext::words).forEach(effects::add);
        condition.add("effects", effects);
        physical.recentDamage().ifPresent(damage -> {
            JsonObject hurt = new JsonObject();
            hurt.addProperty("cause", words(damage.damageTypeKey()));
            damage.attackerEntityId().map(visibleNames::get).ifPresent(name -> hurt.addProperty("by", name));
            hurt.addProperty("seconds_ago", Math.max(0,
                    Duration.between(damage.occurredAt(), physical.capturedAt()).toSeconds()));
            condition.add("recent_damage", hurt);
        });
        return condition;
    }

    private static JsonObject hunger(HungerSnapshot hunger) {
        JsonObject food = new JsonObject();
        food.addProperty("food_level", hunger.foodLevel());
        food.addProperty("max_food_level", 20);
        return food;
    }

    private static JsonObject environment(EnvironmentSnapshot environment) {
        JsonObject world = new JsonObject();
        world.addProperty("dimension", words(environment.dimensionKey()));
        RealmKnowledge.current(environment.dimensionKey()).ifPresent(knowledge ->
                world.addProperty("what_you_know_of_this_realm", knowledge));
        world.addProperty("time_of_day", timeOfDay(environment.worldTime()));
        world.addProperty("weather", words(environment.weather().name()));
        world.addProperty("rain_falling_on_me", environment.localPrecipitation());
        world.addProperty("open_sky_above", environment.skyVisible());
        // The biome at the body's feet (Core API 2.106), as the words of its key: "taiga", "windswept savanna".
        String biome = environment.biomeKey();
        if (biome != null && !biome.isBlank() && !EnvironmentSnapshot.UNKNOWN_BIOME.equals(biome)) {
            world.addProperty("kind_of_country", words(biome));
        }
        return world;
    }

    private static JsonObject activity(ActorActivity activity,
                                       ApiResult<ai.epic.core.api.navigation.VehicleTripSnapshot> trip) {
        JsonObject doing = new JsonObject();
        doing.addProperty("navigation_in_progress", activity.navigation().isPresent());
        doing.add("vehicle_trip", VehicleTripContext.of(trip));
        doing.addProperty("sleeping", activity.sleeping());
        doing.addProperty("eating_or_drinking", activity.consume().isPresent());
        doing.addProperty("handling_items", activity.pickup().isPresent() || activity.containerTransfer().isPresent()
                || activity.worldAction().isPresent());
        activity.reflex().ifPresent(reflex -> doing.addProperty("reflex", words(reflex.kind().name())));
        doing.addProperty("craft_in_progress", activity.craft().isPresent());
        doing.addProperty("entity_interaction_in_progress", activity.entityInteraction().isPresent());
        doing.addProperty("exchange_in_progress", !activity.exchanges().isEmpty());
        doing.addProperty("portal_travel_in_progress", activity.portal().isPresent());
        doing.addProperty("idle", activity.idle());
        return doing;
    }

    private static JsonObject carrying(InventorySnapshot inventory) {
        JsonObject carried = new JsonObject();
        carried.addProperty("inventory_owner", "you, the resident speaking; not the player");
        carried.addProperty("meaning", "own carried inventory; actual native hands are captured separately in body_place");
        JsonArray worn = new JsonArray();
        inventory.equipment().entrySet().stream()
                .filter(entry -> entry.getKey() != EquipmentSlot.MAIN_HAND && entry.getKey() != EquipmentSlot.OFF_HAND)
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> worn.add(item(entry.getValue())));
        carried.add("wearing", worn);
        JsonArray items = new JsonArray();
        inventory.aggregateCounts().entrySet().stream()
                .sorted(Map.Entry.<ItemKey, Integer>comparingByValue().reversed()
                        .thenComparing(entry -> entry.getKey().value()))
                .limit(MAX_ITEMS)
                .forEach(entry -> {
                    JsonObject stack = new JsonObject();
                    stack.addProperty("item", words(entry.getKey().value()));
                    stack.addProperty("count", entry.getValue());
                    items.add(stack);
                });
        carried.add("items", items);
        carried.addProperty("complete", inventory.detailsComplete()
                && inventory.aggregateCounts().size() <= MAX_ITEMS);
        return carried;
    }

    private static JsonArray seen(PerceptionSnapshot scene, Optional<WorldPosition> here, PlayerNames players, Optional<Long> tick) {
        JsonArray seen = new JsonArray();
        scene.entities().stream().filter(entity -> !entity.spectator()).limit(MAX_SEEN).forEach(entity -> {
            JsonObject sight = new JsonObject();
            sight.addProperty("what", kind(entity));
            if (player(entity)) {
                // Whitelist observed player facts: never forward arbitrary traits or inventory metadata.
                sight.add("visible_equipment", VisiblePlayerEquipment.of(entity.traits(), tick, scene.capturedTick(), scene.staleAfterTick()));
                // No nametag: only the name this player gave the character, if they gave one.
                Optional.ofNullable(players.given().get(entity.entityId()))
                        .ifPresent(name -> sight.addProperty("name", name));
                if (players.speakingWith().filter(entity.entityId()::equals).isPresent()) {
                    sight.addProperty("the_one_you_are_talking_with", true);
                }
            } else {
                entity.displayName().ifPresent(name -> sight.addProperty("name", name));
            }
            if ("true".equals(entity.traits().get("hostile"))) {
                sight.addProperty("hostile", true);
            }
            here.flatMap(position -> distance(position, entity.position()))
                    .ifPresent(blocks -> sight.addProperty("distance_blocks", blocks));
            seen.add(sight);
        });
        return seen;
    }

    private static JsonArray places(List<LandmarkEvidence> landmarks, Optional<WorldPosition> here) {
        JsonArray places = new JsonArray();
        landmarks.stream().limit(MAX_LANDMARKS).forEach(landmark -> {
            JsonObject place = new JsonObject();
            place.addProperty("what", words(landmark.landmarkKey()));
            place.addProperty("how", landmark.sourceCode());
            here.flatMap(position -> distance(position, landmark.observedAt()))
                    .ifPresent(blocks -> place.addProperty("distance_blocks", blocks));
            places.add(place);
        });
        return places;
    }

    private static JsonArray heard(List<ActorHearingLog.Heard> sounds, Map<UUID, String> visibleNames,
                                   Optional<Long> currentTick) {
        JsonArray heard = new JsonArray();
        sounds.stream().limit(MAX_HEARD).forEach(sound -> {
            JsonObject entry = new JsonObject();
            entry.addProperty("sound", sound.description());
            entry.addProperty("times", sound.count());
            currentTick.ifPresent(now -> entry.addProperty("seconds_ago", Math.max(0, (now - sound.lastTick()) / 20)));
            entry.addProperty("distance_blocks", round(sound.distanceBlocks()));
            sound.sourceEntityId().map(visibleNames::get).ifPresent(name -> entry.addProperty("from", name));
            heard.add(entry);
        });
        return heard;
    }

    private static <T> JsonElement section(ApiResult<T> result, Function<T, ? extends JsonElement> project) {
        return result.succeeded() ? project.apply(result.value().orElseThrow()) : unknown(result.code());
    }

    private static JsonObject unknown(String code) {
        JsonObject unknown = new JsonObject();
        unknown.addProperty("unknown", code);
        return unknown;
    }

    /** What a source is called when a sound or a blow has to be laid at somebody's door. */
    private static String name(VisibleEntityFact entity, PlayerNames players) {
        if (!player(entity)) {
            return entity.displayName().orElse(kind(entity));
        }
        String given = players.given().get(entity.entityId());
        if (given != null) {
            return given;
        }
        return players.speakingWith().filter(entity.entityId()::equals).isPresent()
                ? "the one you are talking with" : "a stranger";
    }

    private static boolean player(VisibleEntityFact entity) {
        return "player".equals(words(entity.entityTypeKey()));
    }

    /** What a seen body is in a resident's words: Core's mannequin body is another villager. */
    private static String kind(VisibleEntityFact entity) {
        String type = words(entity.entityTypeKey());
        return type.equals("mannequin") ? "villager" : type;
    }

    private static String item(ItemStackSnapshot item) {
        String base = words(item.key().value());
        return item.amount() > 1 ? item.amount() + " " + base : base;
    }

    /** {@code minecraft:iron_sword} or {@code IRON_SWORD} becomes {@code iron sword}. */
    static String words(String key) {
        String path = key.substring(key.indexOf(':') + 1);
        return path.replace('_', ' ').replace('/', ' ').toLowerCase(Locale.ROOT);
    }

    /** Minecraft day time: 0 is sunrise, 6000 noon, 12000 sunset, 18000 midnight. */
    static String timeOfDay(long worldTime) {
        long time = Math.floorMod(worldTime, 24_000L);
        if (time < 1_000 || time >= 23_000) {
            return "dawn";
        }
        if (time < 11_000) {
            return time < 6_000 ? "morning" : "afternoon";
        }
        if (time < 13_000) {
            return "dusk";
        }
        return "night";
    }

    private static Optional<Double> distance(WorldPosition from, WorldPosition to) {
        if (!from.worldId().equals(to.worldId())) {
            return Optional.empty();
        }
        double x = from.x() - to.x();
        double y = from.y() - to.y();
        double z = from.z() - to.z();
        return Optional.of(round(Math.sqrt(x * x + y * y + z * z)));
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
