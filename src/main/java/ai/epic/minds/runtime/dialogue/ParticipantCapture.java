package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorKind;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.perception.SightLine;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Decides whether one player and one resident's body may talk with each other at this moment, and
 * can say which rule stood in the way.
 *
 * <p>{@link PaperPlayerDialogue} asks {@link #capture} before every opening, line and reply;
 * {@link ReplyDiagnosis} asks {@link #examine}, which walks the same rules in the same order and
 * writes down what each saw, so an explanation can never name a rule the capture does not apply.
 * The first rule that is not met ends both.
 *
 * <p>Villagers supplies the current character, fresh Core binding and physical evidence the body,
 * Paper liveness and distance, and Core's {@code perception().sightLine} verdict, from the
 * resident's eyes to the player's, whether it sees the player. The supplied entity lookup must
 * recheck Villagers' current roster: its reconciliation index alone can retain a previous body or
 * character. The body must be bound under Core's {@code ActorProviderKey.paperMannequin} key for the
 * entity; other provider namespaces fail closed. A resident whose Villagers activity reads
 * {@code resident_replacing} is nobody to talk to: for those few seconds its profile still names the
 * character that died.
 *
 * <p>Server thread only; another caller is refused. It keeps no state, loads no chunk, controls no
 * actor, and never treats cached activity as current physical evidence.
 */
final class ParticipantCapture {
    /** Villagers' activity code while a death replacement is completing in a resident's bed slot. */
    private static final String REPLACING = "resident_replacing";
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiCoreApi core;
    private final PlayerDialogueSettings settings;
    private final Function<UUID, ApiResult<VillagerMindContext>> byEntity;
    private final BooleanSupplier closed;

    /**
     * Retains services only.
     *
     * @param byEntity Villagers' current resident for a body's entity UUID; a failure means it is not one
     * @param closed whether the owning adapter has been closed
     */
    ParticipantCapture(JavaPlugin plugin, EpicAiCoreApi core, PlayerDialogueSettings settings,
                       Function<UUID, ApiResult<VillagerMindContext>> byEntity, BooleanSupplier closed) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.server = plugin.getServer();
        this.core = Objects.requireNonNull(core, "core");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.byEntity = Objects.requireNonNull(byEntity, "byEntity");
        this.closed = Objects.requireNonNull(closed, "closed");
    }

    /**
     * What one rule saw.
     *
     * @param rule its name, as a lowercase word
     * @param seen what was there, in words
     * @param needs what satisfies it
     */
    record Finding(String rule, boolean met, String seen, String needs) {
    }

    /** The rules walked, and the capture's own refusal code when it refused. */
    record Examination(List<Finding> findings, Optional<String> refusal) {
    }

    /** Hears each rule's outcome as the walk comes to it, and hands it back. */
    @FunctionalInterface
    private interface Witness {
        boolean met(String rule, boolean met, Supplier<String> seen, String needs);
    }

    /**
     * Captures both participants, or says in a coarse code that they may not talk.
     *
     * @param needsSight whether the resident must see the player, as opening a conversation does
     * @param reach the farthest the two may be apart, in blocks
     */
    ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId, boolean needsSight, double reach) {
        return walk(playerId, Objects.requireNonNull(entityId, "entityId"), needsSight, reach, (rule, met, seen, needs) -> met);
    }

    /**
     * Walks the same rules within talking distance and notes each as far as the first that is not met.
     *
     * @param entityId the resident's body, or null when it has none loaded
     * @param needsSight whether the player would open a conversation, rather than go on with one
     */
    Examination examine(UUID playerId, UUID entityId, boolean needsSight) {
        List<Finding> findings = new ArrayList<>();
        ApiResult<DialogueTarget> captured = walk(playerId, entityId, needsSight, settings.maxDistance(),
                (rule, met, seen, needs) -> {
                    findings.add(new Finding(rule, met, seen.get(), needs));
                    return met;
                });
        return new Examination(List.copyOf(findings), captured.succeeded() ? Optional.empty() : Optional.of(captured.code()));
    }

    private ApiResult<DialogueTarget> walk(UUID playerId, UUID entityId, boolean needsSight, double reach, Witness witness) {
        Objects.requireNonNull(playerId, "playerId");
        if (!server.isPrimaryThread()) {
            return unavailable("server_thread_required");
        }
        if (!witness.met("dialogue_enabled", !closed.getAsBoolean() && settings.enabled(),
                () -> "dialogue.enabled is " + settings.enabled() + (closed.getAsBoolean() ? ", and dialogue is closing" : ""),
                "dialogue.enabled: true when the server starts")) {
            return unavailable("player_dialogue_disabled");
        }
        try {
            boolean running = plugin.isEnabled() && server.getPluginManager().isPluginEnabled("EpicAI-Core")
                    && server.getServicesManager().load(EpicAiCoreApi.class) == core;
            if (!witness.met("core_running", running, () -> running ? "the EpicAI-Core service this plugin started with"
                            : "a plugin that is off, or another EpicAI-Core service than this plugin started with",
                    "EpicAI-Core and EpicAI-Minds enabled since the same server start")) {
                return unavailable("player_dialogue_service_unavailable");
            }
            Player player = server.getPlayer(playerId);
            Entity entity = entityId == null ? null : server.getEntity(entityId);
            if (!witness.met("player_online", player != null && player.isOnline() && player.isValid() && player.isInWorld()
                            && playerId.equals(player.getUniqueId()),
                    () -> player == null || !player.isOnline() ? "not online" : "online", "the player online and in a world")
                    || !witness.met("player_alive", !player.isDead(), () -> player.isDead() ? "dead" : "alive",
                            "a living player")
                    || !witness.met("permission", player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION),
                            () -> PaperPlayerDialogue.TALK_PERMISSION + " is "
                                    + player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION),
                            "the permission " + PaperPlayerDialogue.TALK_PERMISSION)
                    || !witness.met("resident_body", entity instanceof Mannequin && entity.isValid() && entity.isInWorld()
                                    && !entity.isDead() && entityId.equals(entity.getUniqueId()),
                            () -> entity == null ? "no loaded body" : entity.isDead() ? "a dead body"
                                    : entity instanceof Mannequin ? "a body" : "something that is no resident's body",
                            "the resident's living body in a loaded chunk")) {
                return unavailable("player_dialogue_participant_unavailable");
            }
            ApiResult<VillagerMindContext> found = byEntity.apply(entityId);
            if (!witness.met("resident_known", found != null && found.succeeded(),
                    () -> found == null ? "no answer from EpicAI-Villagers" : found.code(),
                    "a body EpicAI-Villagers knows as one of its residents")) {
                return unavailable("player_dialogue_resident_unavailable");
            }
            VillagerMindContext resident = found.value().orElseThrow();
            // Until Villagers records a dead character's replacement, its profile still names the dead one.
            if (!witness.met("resident_settled", !REPLACING.equals(resident.activityCode()), resident::activityCode,
                    "a resident that is not just being replaced after a death; that takes a few seconds")) {
                return unavailable("player_dialogue_resident_unavailable");
            }
            ActorId actorId = new ActorId(resident.actorId());
            ApiResult<ActorSnapshot> actor = core.actors().snapshot(actorId);
            ApiResult<PhysicalStateSnapshot> physical = bound(actor, actorId, entityId) ? core.state().physical(actorId) : null;
            if (!witness.met("body_bound", physical != null && physical.succeeded(),
                    () -> physical != null ? physical.code() : actor.succeeded() ? "a body that is not bound to the resident"
                            : actor.code(), "the resident's body bound and alive in EpicAI-Core")) {
                return unavailable("player_dialogue_body_unavailable");
            }
            PhysicalStateSnapshot state = physical.value().orElseThrow();
            if (!witness.met("body_current", actorId.equals(state.actorId()) && Double.isFinite(state.health())
                            && state.health() > 0 && state.capturedTick() == server.getCurrentTick(),
                    () -> "health " + state.health() + ", read " + (server.getCurrentTick() - state.capturedTick())
                            + " ticks ago", "a living body read in this tick")
                    || !witness.met("distance", within(player, entity, state.position(), reach),
                            () -> apart(player, entity, state.position()) + "; the limit is " + reach,
                            "at most dialogue.max-distance-blocks apart in the same world")) {
                return unavailable("player_dialogue_target_unreachable");
            }
            if (needsSight) {
                boolean sees = residentSees(actorId, player);
                if (!witness.met("line_of_sight", sees, () -> sees ? "clear" : "not clear",
                        "nothing between the resident's eyes and the player's; /reply <resident name> does without it")) {
                    return unavailable("player_dialogue_target_unreachable");
                }
            }
            return ApiResult.success(new DialogueTarget(resident.actorId(), resident.characterId(),
                    entityId, playerId, player.getName(), resident.displayName()));
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("player_dialogue_capture_failed");
        }
    }

    private static boolean bound(ApiResult<ActorSnapshot> read, ActorId actorId, UUID entityId) {
        return read.succeeded() && read.value().filter(actor -> actorId.equals(actor.actorId())
                && ActorKind.MANNEQUIN.equals(actor.kind()) && actor.bindingAvailable() && live(actor.lifecycleState())
                && ActorProviderKey.paperMannequin(entityId).equals(actor.providerKey())).isPresent();
    }

    private static boolean live(ActorLifecycleState lifecycle) {
        return lifecycle == ActorLifecycleState.ACTIVE || lifecycle == ActorLifecycleState.HELD;
    }

    /** Whether the player is this near to the resident's position, in one world with it and its body. */
    static boolean within(Player player, Entity entity, WorldPosition position, double blocks) {
        OptionalDouble squared = squaredDistance(player, entity, position);
        return squared.isPresent() && squared.getAsDouble() <= blocks * blocks;
    }

    private static String apart(Player player, Entity entity, WorldPosition position) {
        OptionalDouble squared = squaredDistance(player, entity, position);
        return squared.isEmpty() ? "in different worlds"
                : String.format(Locale.ROOT, "%.1f blocks apart", Math.sqrt(squared.getAsDouble()));
    }

    private static OptionalDouble squaredDistance(Player player, Entity entity, WorldPosition position) {
        if (!position.worldId().equals(player.getWorld().getUID())
                || !position.worldId().equals(entity.getWorld().getUID())) {
            return OptionalDouble.empty();
        }
        Location location = player.getLocation();
        double x = position.x() - location.getX();
        double y = position.y() - location.getY();
        double z = position.z() - location.getZ();
        double squared = x * x + y * y + z * z;
        return Double.isFinite(squared) ? OptionalDouble.of(squared) : OptionalDouble.empty();
    }

    /** Core's visual verdict replaces Paper's ray trace so dialogue sees what the body sees. */
    private boolean residentSees(ActorId actorId, Player player) {
        Location eyes = player.getEyeLocation();
        ApiResult<SightLine> sight = core.perception().sightLine(actorId, new WorldPosition(
                player.getWorld().getUID(), player.getWorld().getKey().asString(),
                eyes.getX(), eyes.getY(), eyes.getZ(), eyes.getYaw(), eyes.getPitch()));
        return sight != null && sight.succeeded() && sight.value().orElseThrow().clear();
    }

    private static <T> ApiResult<T> unavailable(String code) {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, code, "Player dialogue is unavailable.");
    }
}
