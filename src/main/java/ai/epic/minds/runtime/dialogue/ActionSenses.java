package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What a resident's body offers an action's arguments right now: the items it carries and the
 * hostile mobs it sees.
 *
 * <p>{@link ActionMenu} turns a model's words ("bread", "zombie") into the item keys and entity a
 * request needs, and it can only do that against what Core reports for the body at that moment.
 * {@link #read} takes three Core reads on the server thread: the inventory's aggregate counts,
 * the visible scene and the body's position. A read that fails leaves its part empty, so the
 * action that needed it is simply not possible this turn.
 *
 * <p>A hostile is a mob the behavior owner would accept as a fight target, by the same test
 * Villagers applies on submission: a living, hostile, non-spectator entity that is neither a
 * player nor a Core actor, and not one of the kinds residents are never sent at. Filtering here
 * keeps the model from being offered a target that would only be refused. Hostiles are nearest
 * first. This value keeps no live object and nothing here changes the world.
 *
 * @param carried item counts by namespaced item key, as Core's inventory aggregates them
 * @param hostiles the fight targets in sight, nearest first
 */
public record ActionSenses(Map<String, Integer> carried, List<Hostile> hostiles) {
    /** A body that carries nothing and sees nothing hostile, or one Core could not read. */
    public static final ActionSenses NOTHING = new ActionSenses(Map.of(), List.of());
    /** Mob types residents are never sent at, whatever the model asks (Villagers' threat policy). */
    private static final Set<String> NEVER_FOUGHT = Set.of("minecraft:creeper", "minecraft:warden", "minecraft:ghast",
            "minecraft:phantom", "minecraft:shulker", "minecraft:blaze", "minecraft:breeze");

    public ActionSenses {
        carried = Map.copyOf(carried);
        hostiles = List.copyOf(hostiles);
    }

    /** One visible fight target: its entity, its namespaced type key and its distance in blocks. */
    public record Hostile(UUID entityId, String typeKey, double distance) {
        public Hostile {
            Objects.requireNonNull(entityId, "entityId");
            Objects.requireNonNull(typeKey, "typeKey");
        }
    }

    /** Reads the body's carried items and visible hostiles from Core. Server thread only. */
    public static ActionSenses read(EpicAiCoreApi core, UUID actorId) {
        Objects.requireNonNull(core, "core");
        ActorId actor = new ActorId(Objects.requireNonNull(actorId, "actorId"));
        try {
            Map<String, Integer> carried = new LinkedHashMap<>();
            ApiResult<InventorySnapshot> inventory = core.inventory().snapshot(actor);
            if (inventory != null && inventory.succeeded()) {
                inventory.value().orElseThrow().aggregateCounts().forEach((item, count) -> {
                    if (count > 0) {
                        carried.put(item.value(), count);
                    }
                });
            }
            Optional<WorldPosition> here = Optional.empty();
            ApiResult<PhysicalStateSnapshot> physical = core.state().physical(actor);
            if (physical != null && physical.succeeded()) {
                here = Optional.of(physical.value().orElseThrow().position());
            }
            List<Hostile> hostiles = new ArrayList<>();
            ApiResult<PerceptionSnapshot> scene = core.perception().scene(actor);
            if (scene != null && scene.succeeded()) {
                for (VisibleEntityFact entity : scene.value().orElseThrow().entities()) {
                    if (fightable(entity)) {
                        hostiles.add(new Hostile(entity.entityId(), entity.entityTypeKey(), distance(here, entity.position())));
                    }
                }
            }
            hostiles.sort(Comparator.comparingDouble(Hostile::distance));
            return new ActionSenses(carried, hostiles);
        } catch (RuntimeException | LinkageError failure) {
            return NOTHING;
        }
    }

    private static boolean fightable(VisibleEntityFact entity) {
        return entity.actorId().isEmpty() && !entity.spectator() && !"minecraft:player".equals(entity.entityTypeKey())
                && "true".equals(entity.traits().get("living")) && "true".equals(entity.traits().get("hostile"))
                && !NEVER_FOUGHT.contains(entity.entityTypeKey());
    }

    private static double distance(Optional<WorldPosition> here, WorldPosition there) {
        return here.filter(position -> position.worldId().equals(there.worldId()))
                .map(position -> Math.sqrt(position.distanceSquared(there))).orElse(Double.MAX_VALUE);
    }
}
