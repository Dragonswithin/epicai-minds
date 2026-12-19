package ai.epic.minds.runtime.villagers;

import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerFoundItem;
import ai.epic.villagers.api.VillagersApiVersion;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Presents a finder's private return offer or confirmed release to the original dropper.
 * Villagers invokes the presenter on the server thread for held goods and once when it records
 * their physical release. Villagers owns custody, command validation and replay handling.
 * This formatter neither opens dialogue nor retains an item, player session or response.
 */
public final class VillagerFoundItemPresentation implements AutoCloseable {
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiVillagersApi api;
    private final MindsChatPresentation style;
    private AutoCloseable registration;

    private VillagerFoundItemPresentation(JavaPlugin plugin, EpicAiVillagersApi api, MindsChatPresentation style) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.api = api;
        this.style = style;
    }

    /** Registers with the current server-thread authority. Villagers can always present its own return. */
    public static Optional<VillagerFoundItemPresentation> install(JavaPlugin plugin, MindsChatPresentation style) {
        var server = plugin.getServer();
        if (!server.isPrimaryThread() || !server.getPluginManager().isPluginEnabled("EpicAI-Villagers")) { return Optional.empty(); }
        try {
            var api = server.getServicesManager().load(EpicAiVillagersApi.class);
            if (api == null || !api.apiVersion().supports(new VillagersApiVersion(6, 6))) { return Optional.empty(); }
            var owner = new VillagerFoundItemPresentation(plugin, api, style);
            var result = api.foundProperty().register(VillagerConversationHolds.HOLDER, owner::present);
            if (!result.succeeded()) { return Optional.empty(); }
            owner.registration = result.value().orElseThrow();
            return Optional.of(owner);
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().warning("Villagers found-property presenter unavailable; Villagers handles return offers.");
            return Optional.empty();
        }
    }

    private boolean present(VillagerFoundItem item) {
        if (registration == null || !server.isPrimaryThread() || !plugin.isEnabled()
                || !server.getPluginManager().isPluginEnabled("EpicAI-Villagers")
                || server.getServicesManager().load(EpicAiVillagersApi.class) != api) { return false; }
        if (item.state() != VillagerFoundItem.State.HELD && item.state() != VillagerFoundItem.State.RETURNED) {
            return false;
        }
        Player recipient = server.getPlayer(item.player());
        if (recipient == null || !recipient.isOnline() || !item.player().equals(recipient.getUniqueId())) { return false; }
        if (item.state() == VillagerFoundItem.State.RETURNED) {
            recipient.sendMessage(style.warning(item.residentName(), "I put it down for you."));
            return true;
        }
        String key = item.item().value();
        String name = key.substring(key.indexOf(':') + 1).replace('_', ' ');
        if (item.amount() > 1) { name += " (" + item.amount() + ")"; }
        var prompt = style.warning(item.residentName(), "Hey, you dropped your " + name + ". Would you like it back? ")
                .append(Component.text("[Return]", style.criticalColor()).clickEvent(
                        ClickEvent.runCommand("/epicaivillagers return " + item.claim())));
        recipient.sendMessage(prompt);
        return true;
    }

    /** Detaches the exact formatter registration; the owner's standalone return control remains usable. */
    @Override public void close() {
        var owned = registration;
        registration = null;
        if (owned == null) { return; }
        try { owned.close(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Found-item presenter removal interrupted", interrupted);
        } catch (Exception failure) { throw new IllegalStateException("Found-item presenter removal failed", failure); }
    }
}
