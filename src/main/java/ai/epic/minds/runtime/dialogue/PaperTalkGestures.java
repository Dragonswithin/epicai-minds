package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Turns what a player does in the world into a conversation with a resident, so that talking
 * needs no command.
 *
 * <p>Private dialogue requires {@link PaperPlayerDialogue#TALK_PERMISSION}. A physical gift uses
 * only the explicit player's sneak-use, a visible resident, and Villagers' native window authority.
 * <ul>
 * <li><b>A right-click on a resident.</b> Core publishes it as an {@code INTERACTION} event with a
 * {@code PlayerInteraction} of action {@code USE}, and this owner subscribes to those instead of
 * listening to Paper for the same click. Ordinary use opens a conversation through
 * {@link PlayerDialogueService#open}. Sneak-use opens only the current giver's native Villagers
 * gift window for this exact character. Neither gesture requests model output or transfers an item.</li>
 * <li><b>A chat line.</b> Only the same player's right-clicked conversation may receive it.
 * Public chat passes through without reading the message, including when the player looks at
 * a resident or one invites them to speak. The server thread revalidates the clicked session
 * before accepting the private line.</li>
 * <li><b>Leaving the server</b> ends the player's conversation.</li>
 * </ul>
 *
 * <p>Paper fires the legacy {@code AsyncPlayerChatEvent} before {@link AsyncChatEvent} and copies its
 * cancellation onto the modern event. Plugins that read only the legacy event (CoreProtect's chat
 * log, DiscordSRV unless {@code UseModernPaperChatEvent}) would otherwise record or relay a private
 * line: on 2026-12-06 a player's words to a resident reached Discord that way. So
 * {@link #onLegacyChat} claims a line for a clicked session at {@link EventPriority#LOWEST} and
 * cancels it there, and {@link #onChat} accepts a cancelled modern event only when it carries that
 * claim; a line another plugin cancelled (a mute, for one) is still never taken.
 *
 * <p>When an off-thread Paper event finds a clicked session, this listener cancels public
 * delivery immediately. It waits at most {@link #CHAT_WAIT_MILLIS} for the server thread to
 * claim the private turn. Timeout, scheduler failure and session replacement discard an
 * unclaimed line. A body is a resident only if Villagers' current roster knows it. Nothing here
 * captures participants, holds a resident or reaches a model: {@link PlayerDialogueService} and
 * its {@link PlayerDialoguePort} authorize every turn.
 *
 * <p>A turn that does not publish logs the stable reason code at most once per minute per player and reason. No line carries model text or a player's words. {@link #install}
 * and {@link #close} need the server thread; close removes this owner's listeners and its Core
 * subscription and leaves the service to its owner.
 */
public final class PaperTalkGestures implements Listener, AutoCloseable {
    /** Longest an off-thread chat line waits for the server thread to say whom it is for. */
    static final long CHAT_WAIT_MILLIS = 2_000;
    private static final long REPORT_LOG_INTERVAL_MILLIS = 60_000;
    private static final PluginKey SUBSCRIBER = new PluginKey("epicai-minds");
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiCoreApi core;
    private final PlayerDialogueSettings settings;
    private final Function<UUID, ApiResult<VillagerMindContext>> byEntity;
    private final java.util.function.Supplier<Optional<ResidentActionPort>> gifts;
    private final Map<UUID, Map<String, Long>> reported = new HashMap<>();
    /** Players whose current line {@link #onLegacyChat} claimed; {@link #onChat} consumes the mark on the same chat thread. */
    private final Set<UUID> claimedLegacy = ConcurrentHashMap.newKeySet();
    private volatile PlayerDialogueService service;
    private EventSubscription clicks;
    private volatile boolean closed;

    /**
     * Retains services only; nothing is registered until {@link #install}.
     *
     * @param byEntity Villagers' current resident for a body's entity UUID; a failure means it is not one
     */
    public PaperTalkGestures(JavaPlugin plugin, EpicAiCoreApi core, PlayerDialogueSettings settings,
                             Function<UUID, ApiResult<VillagerMindContext>> byEntity) {
        this(plugin, core, settings, byEntity, Optional::empty);
    }

    /** Installs the same single Core interaction listener for talking and the owner's native gift window. */
    public PaperTalkGestures(JavaPlugin plugin, EpicAiCoreApi core, PlayerDialogueSettings settings,
                             Function<UUID, ApiResult<VillagerMindContext>> byEntity,
                             java.util.function.Supplier<Optional<ResidentActionPort>> gifts) {
        this.gifts = Objects.requireNonNull(gifts);
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.server = plugin.getServer();
        this.core = Objects.requireNonNull(core, "core");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.byEntity = Objects.requireNonNull(byEntity, "byEntity");
    }

    /**
     * Starts listening, once, on the server thread. Chat and quitting always work; if Core refuses
     * the subscription, a right-click does nothing and the log says why.
     */
    public void install(PlayerDialogueService controller) {
        requireServerThread();
        if (closed || service != null) {
            throw new IllegalStateException("Talk gestures are already installed or closed.");
        }
        service = Objects.requireNonNull(controller, "controller");
        try {
            server.getPluginManager().registerEvents(this, plugin);
            ApiResult<EventSubscription> subscribed = core.events().subscribe(SUBSCRIBER,
                    Set.of(CoreEventKind.INTERACTION), this::onCoreEvent);
            if (subscribed != null && subscribed.succeeded()) {
                clicks = subscribed.value().orElseThrow();
            } else {
                plugin.getLogger().warning("Right-clicking a resident will not open a conversation: Core refused the "
                        + "interaction subscription (" + (subscribed == null ? "no_answer" : subscribed.code()) + ").");
            }
        } catch (RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    /** Normal use opens talk; sneak-use asks the owner to open an empty gift window without entering dialogue. */
    void onCoreEvent(CoreEvent event) {
        if (closed || service == null || event.actorId().isEmpty()
                || !(event.detail().orElse(null) instanceof CoreEventDetail.PlayerInteraction interaction)
                || interaction.action() != CoreEventDetail.InteractionAction.USE || !server.isPrimaryThread()) {
            return;
        }
        Player player = server.getPlayer(interaction.playerId());
        if (player == null || !player.isOnline() || player.isDead()) {
            return;
        }
        UUID playerId = player.getUniqueId();
        try {
            boolean gift = GiftOpeningPolicy.gesture(interaction.action(), player.isSneaking()) == GiftOpeningPolicy.Gesture.GIFT_WINDOW;
            if (!gift && (!settings.enabled() || !player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION))) {
                return;
            }
            UUID actorId = event.actorId().orElseThrow().value();
            Optional<ResidentBody> body = boundBody(actorId);
            if (body.isEmpty()) {
                return;
            }
            ResidentBody bound = body.orElseThrow();
            UUID entityId = bound.entityId();
            if (gift) {
                Entity visible = server.getEntity(entityId);
                if (!(visible instanceof Mannequin) || !visible.isValid() || visible.isDead()
                        || !player.canSee(visible) || !player.hasLineOfSight(visible)) {
                    return;
                }
                ResidentActionPort.requestGiftWindow(gifts, actorId, bound.characterId(), playerId)
                        .whenComplete((sessionId, error) -> {
                            if (error != null || sessionId == null || sessionId.isEmpty()) {
                                onServer(() -> {
                                    if (!closed && plugin.isEnabled() && server.getPlayer(playerId) == player && player.isOnline()) {
                                        logOnce(playerId, "gift_window_unavailable");
                                    }
                                });
                            }
                        });
                return;
            }
            String outcome = service.open(playerId, entityId);
            if (!PlayerDialogueService.OPENED.equals(outcome) && !PlayerDialogueService.SWITCHING.equals(outcome)) {
                logOnce(playerId, outcome);
            }
        } catch (RuntimeException | LinkageError failure) {
            logOnce(playerId, "dialogue_failed");
        }
    }

    /**
     * Cancels the legacy event of a line meant for the player's clicked session, before any plugin
     * that reads only that event can record or relay it, and marks the line as claimed for
     * {@link #onChat}. Reads no message text; every other line is left as it is.
     */
    @SuppressWarnings("deprecation") // Deprecated by Paper, but other plugins still read it; that is the point.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLegacyChat(org.bukkit.event.player.AsyncPlayerChatEvent event) {
        Player player = event.getPlayer();
        if (focusFor(player).isEmpty()) {
            return;
        }
        claimedLegacy.add(player.getUniqueId());
        event.setCancelled(true);
    }

    /** Takes a chat line that is meant for a resident out of chat; every other line is left as it is. */
    @EventHandler(priority = EventPriority.HIGH)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        boolean claimed = claimedLegacy.remove(playerId);
        if (event.isCancelled() && !claimed) {
            return; // Another plugin withheld this line; it is not ours to take.
        }
        Optional<DialogueSession> focus = focusFor(player);
        if (focus.isEmpty()) {
            if (claimed) {
                event.setCancelled(true); // Claimed as private: never let it fall back into public chat.
            }
            return;
        }
        // Once typed into an explicit conversation, these words must never reach public chat or a relay.
        event.setCancelled(true);
        DialogueSession clicked = focus.orElseThrow();
        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        AtomicBoolean available = new AtomicBoolean(true);
        if (server.isPrimaryThread()) {
            spoken(playerId, clicked, text, available);
            return;
        }
        Future<?> asked = null;
        try {
            asked = server.getScheduler().callSyncMethod(plugin, () -> {
                spoken(playerId, clicked, text, available);
                return null;
            });
            asked.get(CHAT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RuntimeException failure) {
            // The line is already private. A queued operation must not revive it after this wait.
        } finally {
            if (available.compareAndSet(true, false) && asked != null) {
                asked.cancel(false);
            }
        }
    }

    /** The player's clicked session that a chat line goes to, when dialogue is on and they may talk. */
    private Optional<DialogueSession> focusFor(Player player) {
        PlayerDialogueService controller = service;
        if (closed || controller == null || !settings.enabled()
                || !player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)) {
            return Optional.empty();
        }
        return controller.chatFocus(player.getUniqueId());
    }

    /** Delivers a claimed private line to its original clicked session at most once, on the server thread. */
    private void spoken(UUID playerId, DialogueSession clicked, String text, AtomicBoolean available) {
        PlayerDialogueService controller = service;
        if (closed || controller == null || !server.isPrimaryThread()) {
            return;
        }
        Player player = server.getPlayer(playerId);
        if (player == null || !player.isOnline() || !player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)
                || !available.compareAndSet(true, false)) {
            return;
        }
        try {
            controller.sayFromChat(clicked, text).ifPresent(turn ->
                    turn.whenComplete((result, failure) -> report(playerId, result, failure)));
        } catch (RuntimeException | LinkageError failure) {
            report(playerId, null, failure);
        }
    }

    /** Quit ends the player's conversation through the controller; this listener retains no player. */
    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        reported.remove(event.getPlayer().getUniqueId());
        claimedLegacy.remove(event.getPlayer().getUniqueId());
        if (!closed && service != null) {
            service.end(event.getPlayer().getUniqueId());
        }
    }

    /** Removes this owner's listeners and subscription; the caller owns closing the dialogue controller. */
    @Override
    public void close() {
        requireServerThread();
        if (closed) {
            return;
        }
        closed = true;
        HandlerList.unregisterAll(this);
        if (clicks != null) {
            try {
                clicks.close();
            } catch (RuntimeException | LinkageError failure) {
                // Core is going away with us; a closed owner ignores any late event.
            }
            clicks = null;
        }
        service = null;
    }

    /** The resident whose body is under the player's crosshair within talking distance. */
    public Optional<UUID> aimedResident(Player player) {
        Entity aimed = player.getTargetEntity((int) Math.ceil(settings.maxDistance()), false);
        if (!(aimed instanceof Mannequin)) {
            return Optional.empty();
        }
        ApiResult<VillagerMindContext> resident = byEntity.apply(aimed.getUniqueId());
        return resident != null && resident.succeeded() ? Optional.of(aimed.getUniqueId()) : Optional.empty();
    }

    /** The Paper entity of an actor's mannequin body, when Villagers knows that body as a resident. Server thread. */
    public Optional<UUID> residentBody(UUID actorId) {
        return boundBody(actorId).map(ResidentBody::entityId);
    }

    /** The native body and its owner's character from the same guarded interaction lookup. */
    private record ResidentBody(UUID entityId, UUID characterId) { }

    private Optional<ResidentBody> boundBody(UUID actorId) {
        ApiResult<ActorSnapshot> snapshot = core.actors().snapshot(new ActorId(actorId));
        if (snapshot == null || !snapshot.succeeded()) {
            return Optional.empty();
        }
        ActorProviderKey key = snapshot.value().orElseThrow().providerKey();
        if (!ActorProviderKey.PAPER_MANNEQUIN_NAMESPACE.equals(key.namespace())) {
            return Optional.empty();
        }
        UUID entityId;
        try {
            entityId = UUID.fromString(key.value());
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
        ApiResult<VillagerMindContext> resident = byEntity.apply(entityId);
        return resident != null && resident.succeeded()
                ? resident.value().filter(current -> actorId.equals(current.actorId()))
                        .map(current -> new ResidentBody(entityId, current.characterId()))
                : Optional.empty();
    }

    private void report(UUID playerId, DialogueTurnResult result, Throwable failure) {
        if (failure == null && result != null && (result.status() == DialogueTurnResult.Status.PUBLISHED
                || result.status() == DialogueTurnResult.Status.BUSY_FALLBACK
                || result.status() == DialogueTurnResult.Status.CANCELLED)) {
            return;
        }
        String reason = failure != null || result == null ? "dialogue_failed" : result.reason();
        onServer(() -> {
            if (!closed && plugin.isEnabled()) {
                logOnce(playerId, reason);
            }
        });
    }

    /** Dispatches player notices without touching a Bukkit player from an asynchronous owner callback. */
    private void onServer(Runnable notify) {
        try {
            if (server.isPrimaryThread()) {
                notify.run();
            } else {
                server.getScheduler().runTask(plugin, notify);
            }
        } catch (RuntimeException failureToDispatch) {
            // Disable can race an asynchronous completion; no chat or logging is needed then.
        }
    }

    /** Logs a failed turn's reason code for an operator, once a minute per player and reason. Server thread. */
    private void logOnce(UUID playerId, String reason) {
        long now = System.currentTimeMillis();
        Map<String, Long> reasons = reported.computeIfAbsent(playerId, ignored -> new HashMap<>());
        Long last = reasons.get(reason);
        if (last != null && now - last < REPORT_LOG_INTERVAL_MILLIS) {
            return;
        }
        if (reasons.size() >= 32) {
            reasons.clear();
        }
        reasons.put(reason, now);
        plugin.getLogger().info("A dialogue turn for player " + playerId + " did not publish (" + reason + ").");
    }

    private void requireServerThread() {
        if (!server.isPrimaryThread()) {
            throw new IllegalStateException("Talk gestures are installed and closed on the server thread.");
        }
    }

}
