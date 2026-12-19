package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.minds.runtime.dialogue.GiftRequestWords;
import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerRequestService;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import org.bukkit.Server;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Thanks the original connected donor for items a resident actually received in a native gift window.
 * {@link VillagerResidentActions} starts a server-thread watch at the existing private journal head
 * before asking Villagers to open a window. Only its returned session and a subsequent matching
 * {@link VillagerGiftReceipt} can confirm delivery. A Paper inventory close wakes the watch but proves no transfer.
 * A slower read also covers a native menu without a Paper close notification. Idle servers perform no gift checks.
 * The durable memory reader has its own cursor. No watch survives quit, expiry or plugin shutdown.
 */
final class VillagerWindowGiftThanks implements Listener {
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiVillagersApi api;
    private final MindsChatPresentation chat;
    private final BooleanSupplier available;
    private final Clock clock;
    private final Set<Window> windows = new HashSet<>();
    private BukkitTask task;

    VillagerWindowGiftThanks(JavaPlugin plugin, EpicAiVillagersApi api, MindsChatPresentation chat,
                             BooleanSupplier available, Clock clock) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.api = api;
        this.chat = chat;
        this.available = available;
        this.clock = clock;
    }

    Window beforeOpen(UUID actor, UUID character, UUID donor) {
        try {
            Player player = server.getPlayer(donor);
            if (player == null || !player.isOnline() || !donor.equals(player.getUniqueId())) { return null; }
            var head = api.events().replayGifts(VillagerConversationHolds.HOLDER, Optional.empty(), 1);
            if (!head.succeeded()) { return null; }
            var page = head.value().orElseThrow();
            var original = new Window(new ActorId(actor), character, player, player.getWorld().getUID(),
                    new VillagerEventCursor(page.nextCursor().sourceId(), page.highWater()), clock.instant());
            if (task == null) {
                task = server.getScheduler().runTaskTimer(plugin, this::poll, 1L, 10L);
            }
            windows.add(original);
            return original;
        } catch (RuntimeException | LinkageError unavailable) { return null; }
    }

    /** The open may complete off-thread. Even an unknown open never asks Villagers to open another window. */
    void opened(Window original, CompletionStage<Optional<UUID>> opening) {
        if (original == null) { return; }
        opening.whenComplete((session, failure) -> {
            Runnable bind = () -> {
                if (!windows.contains(original)) { return; }
                if (failure != null || session == null || session.isEmpty()) { windows.remove(original); }
                else { original.session = session.orElseThrow(); }
            };
            if (server.isPrimaryThread()) { bind.run(); }
            else if (plugin.isEnabled()) { server.getScheduler().runTask(plugin, bind); }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void closed(InventoryCloseEvent event) {
        for (Window w : windows) {
            if (w.player == event.getPlayer()) { w.sawClose = true; w.nextRead = clock.instant(); }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        windows.removeIf(w -> w.player == event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void disabled(PluginDisableEvent event) {
        if (event.getPlugin() == plugin) {
            windows.clear();
            if (task != null) { task.cancel(); task = null; }
        }
    }

    void poll() {
        Instant now = clock.instant();
        windows.removeIf(w -> {
            if (!available.getAsBoolean() || now.isBefore(w.opened) || !now.isBefore(w.deadline)
                    || !w.player.isOnline() || server.getPlayer(w.player.getUniqueId()) != w.player) { return true; }
            if (w.session == null || now.isBefore(w.nextRead)) { return false; }
            w.nextRead = now.plusSeconds(w.sawClose ? 2 : 5);
            try {
                var result = api.events().replayGifts(VillagerConversationHolds.HOLDER, Optional.of(w.cursor), 16);
                if (!result.succeeded()) { return false; }
                var page = result.value().orElseThrow();
                if (!page.nextCursor().sourceId().equals(w.cursor.sourceId()) || !page.gaps().isEmpty()) { return true; }
                w.cursor = page.nextCursor();
                for (var receipt : page.receipts()) {
                    if (w.session.equals(receipt.sessionId()) && receipt.actorId().equals(w.actor)
                            && receipt.identityId().equals(w.character) && receipt.playerId().equals(w.player.getUniqueId())
                            && receipt.worldId().equals(w.world) && receipt.operationId().equals(receipt.closeEventId())
                            && !receipt.acceptedAt().isBefore(w.opened) && !receipt.acceptedAt().isAfter(now)) {
                        // Consume the native session before presentation, including an uncertain transport outcome.
                        w.session = null;
                        present(w, receipt);
                        return true;
                    }
                }
                return false;
            } catch (RuntimeException | LinkageError unavailable) { return w.session == null; }
        });
        if (windows.isEmpty() && task != null) { task.cancel(); task = null; }
    }

    private void present(Window window, VillagerGiftReceipt receipt) {
        var entity = server.getEntity(receipt.bodyId());
        if (!(entity instanceof Mannequin) || !entity.isValid() || entity.isDead() || !window.world.equals(entity.getWorld().getUID())
                || !window.world.equals(window.player.getWorld().getUID())) { return; }
        var resident = api.residents().byEntity(receipt.bodyId())
                .filter(r -> r.actorId().equals(window.actor) && r.identityId().equals(window.character));
        if (resident.isEmpty()) { return; }
        var delivered = receipt.delivered().stream().map(line ->
                new ResidentActionPort.Stack(line.item().value(), line.amount())).toList();
        window.player.sendMessage(chat.resident(resident.orElseThrow().identityName(), window.player.getName(),
                GiftRequestWords.thanks(delivered), false));
    }

    /** One physical open and its temporary journal position, used only on the server thread. */
    static final class Window {
        final ActorId actor;
        final UUID character;
        final Player player;
        final UUID world;
        final Instant opened;
        final Instant deadline;
        VillagerEventCursor cursor;
        UUID session;
        boolean sawClose;
        Instant nextRead;

        Window(ActorId actor, UUID character, Player player, UUID world, VillagerEventCursor cursor, Instant opened) {
            this.actor = actor;
            this.character = character;
            this.player = player;
            this.world = world;
            this.cursor = cursor;
            this.opened = opened;
            this.nextRead = opened.plusSeconds(5);
            // Allow the owner's final close at its sixty-second deadline to finish publication.
            this.deadline = opened.plusSeconds(2L * VillagerRequestService.MAX_APPROVAL_SECONDS);
        }
    }
}
