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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Captures the participants of a conversation between a player and a resident, and shows what
 * they say to the player and to those near enough to hear.
 *
 * <p>Villagers supplies current character facts, while fresh Core binding/physical evidence,
 * Paper liveness and distance, and Core's {@code perception().sightLine} verdict from the
 * resident's eyes to the player's eyes authorize each capture. The sight line is asked only to
 * open a conversation ({@link #capture}); a further line ({@link #captureOpen}) needs the same
 * identity, body and distance but not sight, and a reply ({@link #publish}) needs the same
 * identity and body within {@code dialogue.hearing-radius-blocks} rather than talking distance,
 * so a reply already asked for is not lost when one of the two has moved a few blocks. The
 * supplied entity lookup must recheck Villagers' current roster: its reconciliation index alone
 * can retain a previous body or character. The body must be bound under Core's
 * {@code ActorProviderKey.paperMannequin} key for the targeted entity; other provider namespaces
 * fail closed. A resident whose Villagers activity reads {@code resident_replacing} is nobody to
 * talk to: for those few seconds its profile still names the character that died.
 * No capture loads chunks, controls actors or treats cached activity as current physical evidence.
 * {@link #presence} is the lighter repeating read that decides whether an open conversation
 * continues, and {@link #notice} carries its status lines to the player. The permission to talk
 * is read at every capture and publication, by {@link #presence}, which tells a player who lost
 * it apart from one who walked away, and by {@link #permitted} before a conversation is remembered.
 *
 * <p>A conversation is heard. {@link #listeners} names the other online, living
 * players who hold the talk permission and stand within {@code dialogue.overhear-radius-blocks}
 * of the resident's body, by Core's physical position. An addressed player receives the resident's line privately, including a greeting
 * before they open a conversation. Other participants receive the shared exchange; bystanders
 * see only the resident's overhead speech. Delayed pages recheck the target and eligible listeners.
 *
 * <p>{@link PlayerDialogueService} owns sessions, generation, cancellation and memory, and
 * {@link PaperTalkGestures} what a player does to talk. This owner registers nothing; its caller
 * closes it on the server thread. Every publication recaptures and compares all target fields,
 * including names, before any send. A true result means the server accepted the send to the
 * player being answered through chat or the first overhead page. No log line
 * carries model text or a player's words.
 */
public final class PaperPlayerDialogue implements PlayerDialoguePort, AutoCloseable {
    private BiConsumer<UUID, String> sentNotice = (player, line) -> { };
    /** Gates every act and capture that would send a player's words to a model, and every line shown. */
    public static final String TALK_PERMISSION = "epicai.minds.talk";
    /** Gates {@code /minds usage} and {@code /minds nature}. */
    public static final String ADMIN_PERMISSION = "epicai.minds.admin";
    /** Villagers' activity code while a death replacement is completing in a resident's bed slot. */
    private static final String REPLACING = "resident_replacing";
    /** Most lines one reply is shown in over a resident's head. */
    static final int MAX_OVERHEAD_PAGES = 3;
    /** Ticks a line shows over a resident's head beside one for each of its characters, and the least it shows. */
    private static final int OVERHEAD_BASE_TICKS = 30;
    private static final int OVERHEAD_MIN_TICKS = 60;
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiCoreApi core;
    private final PlayerDialogueSettings settings;
    private final Function<UUID, ApiResult<VillagerMindContext>> byEntity;
    private final Supplier<Optional<ResidentSpeechPort>> speech;
    private final ai.epic.minds.runtime.chat.MindsChatPresentation chat;
    /** The newest reply being shown over each resident's head, so an older one's later lines are dropped. */
    private final Map<UUID, Integer> speaking = new HashMap<>();
    private volatile boolean closed;

    /** An adapter whose replies show in chat alone. */
    public PaperPlayerDialogue(JavaPlugin plugin, EpicAiCoreApi core, PlayerDialogueSettings settings,
                               Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                               ai.epic.minds.runtime.chat.MindsChatPresentation chat) {
        this(plugin, core, settings, byEntity, Optional::empty, chat);
    }

    /**
     * Retains services only; construction performs no live capture or registration.
     *
     * @param byEntity Villagers' current resident for a body's entity UUID; a failure means it is not one
     * @param speech the way to put a reply over a resident's head, resolved at each reply
     */
    public PaperPlayerDialogue(JavaPlugin plugin, EpicAiCoreApi core, PlayerDialogueSettings settings,
                               Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                               Supplier<Optional<ResidentSpeechPort>> speech,
                               ai.epic.minds.runtime.chat.MindsChatPresentation chat) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.server = plugin.getServer();
        this.core = Objects.requireNonNull(core, "core");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.byEntity = Objects.requireNonNull(byEntity, "byEntity");
        this.speech = Objects.requireNonNull(speech, "speech");
        this.chat = Objects.requireNonNull(chat, "chat");
    }

    /** Captures current participants without renewing any session or actor-memory binding. */
    @Override
    public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
        return capture(playerId, entityId, true, settings.maxDistance());
    }

    /** As {@link #capture}, for a conversation already open: the resident need not see the player. */
    @Override
    public ApiResult<DialogueTarget> captureOpen(UUID playerId, UUID entityId) {
        return capture(playerId, entityId, false, settings.maxDistance());
    }

    /** As {@link #captureOpen}, within hearing: the resident heard the line before work carried it on. */
    @Override
    public ApiResult<DialogueTarget> captureHeard(UUID playerId, UUID entityId) {
        return capture(playerId, entityId, false, hearing());
    }

    /** The hearing radius, or talking distance where that is configured larger. */
    private double hearing() {
        return Math.max(settings.maxDistance(), settings.hearingRadius());
    }

    /** @param reach the farthest the two may be apart, in blocks */
    private ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId, boolean needsSight, double reach) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(entityId, "entityId");
        if (!server.isPrimaryThread()) {
            return unavailable("server_thread_required");
        }
        if (closed || !settings.enabled()) {
            return unavailable("player_dialogue_disabled");
        }
        try {
            if (!plugin.isEnabled() || !server.getPluginManager().isPluginEnabled("EpicAI-Core")
                    || server.getServicesManager().load(EpicAiCoreApi.class) != core) {
                return unavailable("player_dialogue_service_unavailable");
            }
            Player player = server.getPlayer(playerId);
            Entity entity = server.getEntity(entityId);
            if (player == null || !player.isOnline() || !player.isValid() || !player.isInWorld()
                    || !playerId.equals(player.getUniqueId()) || player.isDead() || !player.hasPermission(TALK_PERMISSION)
                    || !(entity instanceof Mannequin) || !entity.isValid() || !entity.isInWorld()
                    || entity.isDead() || !entityId.equals(entity.getUniqueId())) {
                return unavailable("player_dialogue_participant_unavailable");
            }
            ApiResult<VillagerMindContext> residentResult = byEntity.apply(entityId);
            if (residentResult == null || !residentResult.succeeded()) {
                return unavailable("player_dialogue_resident_unavailable");
            }
            VillagerMindContext resident = residentResult.value().orElseThrow();
            if (REPLACING.equals(resident.activityCode())) {
                // Until Villagers records a dead character's replacement, its profile still names the dead one.
                return unavailable("player_dialogue_resident_unavailable");
            }
            ActorId actorId = new ActorId(resident.actorId());
            ApiResult<ActorSnapshot> actorResult = core.actors().snapshot(actorId);
            if (!actorResult.succeeded()) {
                return unavailable("player_dialogue_body_unavailable");
            }
            ActorSnapshot actor = actorResult.value().orElseThrow();
            if (!actorId.equals(actor.actorId()) || !ActorKind.MANNEQUIN.equals(actor.kind())
                    || !actor.bindingAvailable() || !liveLifecycle(actor.lifecycleState())
                    || !ActorProviderKey.paperMannequin(entityId).equals(actor.providerKey())) {
                return unavailable("player_dialogue_body_unavailable");
            }
            ApiResult<PhysicalStateSnapshot> physicalResult = core.state().physical(actorId);
            if (!physicalResult.succeeded()) {
                return unavailable("player_dialogue_body_unavailable");
            }
            PhysicalStateSnapshot physical = physicalResult.value().orElseThrow();
            if (!actorId.equals(physical.actorId()) || !Double.isFinite(physical.health()) || !(physical.health() > 0)
                    || physical.capturedTick() != server.getCurrentTick()
                    || !within(player, entity, physical.position(), reach)
                    || (needsSight && !residentSees(actorId, player))) {
                return unavailable("player_dialogue_target_unreachable");
            }
            return ApiResult.success(new DialogueTarget(resident.actorId(), resident.characterId(),
                    entityId, playerId, player.getName(), resident.displayName()));
        } catch (RuntimeException | LinkageError failure) {
            return unavailable("player_dialogue_capture_failed");
        }
    }

    /** Samples the same monotonic tick used by the Paper scheduler for the actual click and its expiry. */
    @Override
    public OptionalInt currentServerTick() {
        return server.isPrimaryThread() ? OptionalInt.of(server.getCurrentTick()) : OptionalInt.empty();
    }

    /** Reads liveness and Core position only; sight and identity stay with capture and the sweep. */
    @Override
    public Presence presence(DialogueTarget target) {
        Objects.requireNonNull(target, "target");
        if (closed || !server.isPrimaryThread()) {
            return Presence.UNKNOWN;
        }
        try {
            Player player = server.getPlayer(target.playerId());
            if (player == null || !player.isOnline()) {
                return Presence.PLAYER_GONE;
            }
            if (!player.hasPermission(TALK_PERMISSION)) {
                return Presence.PLAYER_BARRED;
            }
            Entity entity = server.getEntity(target.entityId());
            if (!(entity instanceof Mannequin) || !entity.isValid() || entity.isDead()) {
                return Presence.RESIDENT_GONE;
            }
            ApiResult<PhysicalStateSnapshot> physical = core.state().physical(new ActorId(target.actorId()));
            if (!physical.succeeded()) {
                return physical.outcome() == ApiOutcome.NOT_FOUND ? Presence.RESIDENT_GONE : Presence.UNKNOWN;
            }
            PhysicalStateSnapshot state = physical.value().orElseThrow();
            if (!Double.isFinite(state.health()) || !(state.health() > 0)) {
                return Presence.RESIDENT_GONE;
            }
            return within(player, entity, state.position(), settings.maxDistance())
                    ? Presence.PRESENT : Presence.OUT_OF_RANGE;
        } catch (RuntimeException | LinkageError failure) {
            return Presence.UNKNOWN;
        }
    }

    @Override
    public Optional<WorldPosition> playerPosition(UUID playerId) {
        if (closed || !server.isPrimaryThread()) { return Optional.empty(); }
        Player player = server.getPlayer(playerId);
        if (player == null || !player.isOnline()) { return Optional.empty(); }
        Location feet = player.getLocation();
        return Optional.of(new WorldPosition(feet.getWorld().getUID(), feet.getWorld().getKey().asString(),
                feet.getX(), feet.getY(), feet.getZ(), 0, 0));
    }

    @Override
    public boolean residentWithin(DialogueTarget target, WorldPosition previousPlayer) {
        if (closed || !server.isPrimaryThread()) { return false; }
        return core.state().physical(new ActorId(target.actorId())).value()
                .map(PhysicalStateSnapshot::position)
                .filter(body -> body.worldId().equals(previousPlayer.worldId()))
                .filter(body -> body.distanceSquared(previousPlayer) <= settings.maxDistance() * settings.maxDistance())
                .isPresent();
    }

    @Override
    public boolean isFoodItem(String itemKey) {
        return registeredItem(itemKey, true);
    }

    @Override
    public boolean isItem(String itemKey) {
        return registeredItem(itemKey, false);
    }

    private boolean registeredItem(String itemKey, boolean foodOnly) {
        if (closed || !server.isPrimaryThread() || !itemKey.startsWith("minecraft:")) { return false; }
        try {
            var material = org.bukkit.Material.matchMaterial(itemKey);
            return material != null && material.isItem() && material.getKey().asString().equals(itemKey)
                    && (!foodOnly || material.isEdible());
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    @Override
    public boolean seesPlayerCrouching(DialogueTarget target) {
        if (closed || !server.isPrimaryThread()) { return false; }
        Player player = server.getPlayer(target.playerId());
        return player != null && player.isOnline() && player.isSneaking()
                && capture(target.playerId(), target.entityId()).value().filter(target::equals).isPresent();
    }

    /** An online player must still hold the talk permission; one who has left cannot be asked and is not refused. */
    @Override
    public boolean permitted(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        if (closed || !server.isPrimaryThread()) {
            return false;
        }
        try {
            Player player = server.getPlayer(playerId);
            return player == null || !player.isOnline() || player.hasPermission(TALK_PERMISSION);
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /** Sends the resident's words only to the original player after rechecking identity, permission and earshot. */
    @Override
    public boolean privateResidentReply(DialogueTarget target, String text) {
        if (closed || !server.isPrimaryThread()) {
            return false;
        }
        try {
            PublishedDialogue.requireText(text, PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS, "text");
            if (captureHeard(target.playerId(), target.entityId()).value().filter(target::equals).isEmpty()) {
                return false;
            }
            Player player = server.getPlayer(target.playerId());
            if (player == null) {
                return false;
            }
            player.sendMessage(chat.resident(target.residentName(), target.playerName(), text, false));
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** Confirms a newly opened dialogue only to the player who chose it, through the private notice style. */
    @Override
    public void opened(DialogueTarget target) {
        notice(target.playerId(), "Chat with " + target.residentName() + " started.");
    }

    /** Observes a system notice only after the send to its online recipient returns. */
    public void onNoticeSent(BiConsumer<UUID, String> observer) {
        sentNotice = Objects.requireNonNull(observer);
    }

    /**
     * Marks the end of a talk so it cannot be missed: a bold line in the chat box naming the resident
     * (the chat line is enough; an on-screen title was too much). Server thread only;
     * an offline player is simply not told.
     */
    @Override
    public void chatEnded(DialogueTarget target) {
        if (closed || !server.isPrimaryThread()) {
            return;
        }
        Player player = server.getPlayer(target.playerId());
        if (player != null && player.isOnline()) {
            player.sendMessage(chat.ended("Chat with " + target.residentName() + " ended."));
        }
    }

    /** Sends one status line on the server thread; off-thread callers are dropped, not posted. */
    @Override
    public void notice(UUID playerId, String text) {
        Objects.requireNonNull(playerId, "playerId");
        if (closed || !server.isPrimaryThread()) {
            return;
        }
        Player player = server.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            player.sendMessage(chat.notice(text));
            sentNotice.accept(playerId, text);
        }
    }

    /** As the audience-aware {@link #publish}, with nobody else to hear. */
    @Override
    public boolean publish(DialogueTarget expected, String text) {
        return publish(expected, text, List.of(), java.util.Set.of(expected.playerId()));
    }

    /**
     * Rechecks identity, body and hearing before publishing the reply. Captured listeners still
     * in range may see overhead speech. Private chat reaches the supplied addressee and any eligible participants.
     * Sending a private line does not subscribe the recipient to a conversation.
     */
    @Override
    public boolean publish(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
        return publish(expected, text, listeners, participants, ignored -> { });
    }

    @Override
    public boolean publish(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants,
                           Consumer<UUID> privateRecipient) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(listeners, "listeners");
        if (!server.isPrimaryThread()) {
            return false;
        }
        try {
            PublishedDialogue.requireText(text, PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS, "text");
            ApiResult<DialogueTarget> captured = capture(expected.playerId(), expected.entityId(), false, hearing());
            if (!captured.succeeded() || !expected.equals(captured.value().orElseThrow())) {
                return false;
            }
            Player player = server.getPlayer(expected.playerId());
            if (player == null) {
                return false;
            }
            List<Player> heardBy = stillHearing(expected, listeners);
            boolean addressed = participants.contains(expected.playerId());
            if (addressed) {
                player.sendMessage(chat.resident(expected.residentName(), expected.playerName(), text, false));
            }
            for (Player listener : heardBy) {
                if (participants.contains(listener.getUniqueId())) {
                    listener.sendMessage(chat.resident(expected.residentName(), expected.playerName(), text, false));
                    privateRecipient.accept(listener.getUniqueId());
                }
            }
            boolean shownOverhead = overhead(expected, text, listeners);
            return addressed || shownOverhead;
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /** Returns whether the first overhead page was accepted for this target. */
    private boolean overhead(DialogueTarget target, String text, List<UUID> listeners) {
        try {
            Optional<ResidentSpeechPort> port = speech.get();
            if (port.isEmpty()) {
                return false;
            }
            List<String> pages = ResidentSpeechPort.pages(text, port.orElseThrow().maxCharacters(), MAX_OVERHEAD_PAGES);
            if (!pages.isEmpty()) {
                return page(target, List.copyOf(listeners), pages, 0, speaking.merge(target.actorId(), 1, Integer::sum));
            }
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
        return false;
    }

    /**
     * Shows one line of a reply and books the next for the tick this one ends. The lines stop when a
     * newer reply from the same resident has begun, when the line is refused, or when the player
     * has left.
     *
     * @param turn the number this reply was given in {@link #speaking}
     */
    private boolean page(DialogueTarget target, List<UUID> listeners, List<String> pages, int index, int turn) {
        if (closed || !server.isPrimaryThread() || !Integer.valueOf(turn).equals(speaking.get(target.actorId()))) {
            return false;
        }
        try {
            Player player = server.getPlayer(target.playerId());
            Optional<ResidentSpeechPort> port = speech.get();
            if (player != null && player.isOnline() && port.isPresent()
                    && (index == 0 || captureHeard(target.playerId(), target.entityId()).value()
                            .filter(target::equals).isPresent())) {
                List<UUID> audience = new ArrayList<>();
                audience.add(player.getUniqueId());
                stillHearing(target, listeners).forEach(listener -> audience.add(listener.getUniqueId()));
                String shown = pages.get(index);
                int ticks = Math.max(OVERHEAD_MIN_TICKS, OVERHEAD_BASE_TICKS + shown.length());
                if (port.orElseThrow().say(target.actorId(), shown, ticks, audience)) {
                    if (index + 1 < pages.size()) {
                        server.getScheduler().runTaskLater(plugin,
                                () -> page(target, listeners, pages, index + 1, turn), ticks);
                    } else {
                        speaking.remove(target.actorId(), turn);
                    }
                    return true;
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            // A refused or unavailable page ends this overhead publication.
        }
        speaking.remove(target.actorId(), turn);
        return false;
    }

    /** The other players who would hear this conversation now; nobody when the resident's body cannot be read. */
    @Override
    public List<UUID> listeners(DialogueTarget target) {
        Objects.requireNonNull(target, "target");
        if (closed || !server.isPrimaryThread() || !(settings.overhearRadius() > 0)) {
            return List.of();
        }
        try {
            Optional<WorldPosition> body = body(target);
            if (body.isEmpty()) {
                return List.of();
            }
            List<UUID> near = new ArrayList<>();
            for (Player other : server.getOnlinePlayers()) {
                if (!other.getUniqueId().equals(target.playerId()) && hears(other, body.orElseThrow())) {
                    near.add(other.getUniqueId());
                }
            }
            return List.copyOf(near);
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    /** Shows the player's own line to the player and to those of {@code listeners} still in hearing. */
    @Override
    public void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
        said(target, text, listeners, participants, ignored -> { });
    }

    @Override
    public void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants,
                     Consumer<UUID> privateRecipient) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(listeners, "listeners");
        if (closed || !server.isPrimaryThread()) {
            return;
        }
        try {
            PublishedDialogue.requireText(text, PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS, "text");
            Player player = server.getPlayer(target.playerId());
            if (player == null || !player.isOnline()) {
                return;
            }
            if (participants.contains(target.playerId())) {
                player.sendMessage(chat.playerEcho(target.playerName(), target.residentName(), text, false));
            }
            for (Player listener : stillHearing(target, listeners)) {
                if (participants.contains(listener.getUniqueId())) {
                    listener.sendMessage(chat.playerEcho(target.playerName(), target.residentName(), text, false));
                    privateRecipient.accept(listener.getUniqueId());
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            // The line is answered whether or not it was shown.
        }
    }

    /** Those of the named listeners who are online, permitted and within overhearing of the resident now. */
    private List<Player> stillHearing(DialogueTarget target, List<UUID> listeners) {
        if (listeners.isEmpty() || !(settings.overhearRadius() > 0)) {
            return List.of();
        }
        Optional<WorldPosition> body = body(target);
        if (body.isEmpty()) {
            return List.of();
        }
        List<Player> hearing = new ArrayList<>();
        for (UUID id : listeners) {
            Player listener = server.getPlayer(id);
            if (listener != null && !id.equals(target.playerId()) && hears(listener, body.orElseThrow())
                    && !hearing.contains(listener)) {
                hearing.add(listener);
            }
        }
        return hearing;
    }

    private Optional<WorldPosition> body(DialogueTarget target) {
        ApiResult<PhysicalStateSnapshot> physical = core.state().physical(new ActorId(target.actorId()));
        return physical != null && physical.succeeded()
                ? Optional.of(physical.value().orElseThrow().position()) : Optional.empty();
    }

    private boolean hears(Player other, WorldPosition body) {
        if (!other.isOnline() || other.isDead() || !other.hasPermission(TALK_PERMISSION)
                || !body.worldId().equals(other.getWorld().getUID())) {
            return false;
        }
        Location at = other.getLocation();
        double x = body.x() - at.getX();
        double y = body.y() - at.getY();
        double z = body.z() - at.getZ();
        double squared = x * x + y * y + z * z;
        return Double.isFinite(squared) && squared <= settings.overhearRadius() * settings.overhearRadius();
    }

    /** Stops every capture, notice and line, a booked one included; idempotent, and registers nothing to remove. */
    @Override
    public void close() {
        closed = true;
    }

    private static boolean within(Player player, Entity entity, WorldPosition position, double blocks) {
        Location location = player.getLocation();
        if (!position.worldId().equals(player.getWorld().getUID())
                || !position.worldId().equals(entity.getWorld().getUID())) {
            return false;
        }
        double x = position.x() - location.getX();
        double y = position.y() - location.getY();
        double z = position.z() - location.getZ();
        double squared = x * x + y * y + z * z;
        return Double.isFinite(squared) && squared <= blocks * blocks;
    }

    /** Core's visual verdict replaces Paper's ray trace so dialogue sees what the body sees. */
    private boolean residentSees(ActorId actorId, Player player) {
        Location eyes = player.getEyeLocation();
        ApiResult<SightLine> sight = core.perception().sightLine(actorId, new WorldPosition(
                player.getWorld().getUID(), player.getWorld().getKey().asString(),
                eyes.getX(), eyes.getY(), eyes.getZ(), eyes.getYaw(), eyes.getPitch()));
        return sight != null && sight.succeeded() && sight.value().orElseThrow().clear();
    }

    private static boolean liveLifecycle(ActorLifecycleState lifecycle) {
        return lifecycle == ActorLifecycleState.ACTIVE || lifecycle == ActorLifecycleState.HELD;
    }

    private static <T> ApiResult<T> unavailable(String code) {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, code, "Player dialogue is unavailable.");
    }
}
