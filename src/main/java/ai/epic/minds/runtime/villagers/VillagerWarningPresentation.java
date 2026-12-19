package ai.epic.minds.runtime.villagers;

import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerLiteralWarning;
import ai.epic.villagers.api.VillagerWarningDelivery;
import ai.epic.villagers.api.VillagerWarningService;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Owns an optional synchronous formatter registration; Villagers retains warning policy and fallback. */
public final class VillagerWarningPresentation implements AutoCloseable {
    private final JavaPlugin plugin;
    private final Server server;
    private final EpicAiVillagersApi api;
    private final MindsChatPresentation style;
    private VillagerWarningService.Registration registration;
    private boolean closed;

    private VillagerWarningPresentation(JavaPlugin plugin, EpicAiVillagersApi api, MindsChatPresentation style) {
        this.plugin = Objects.requireNonNull(plugin);
        server = plugin.getServer();
        this.api = Objects.requireNonNull(api);
        this.style = Objects.requireNonNull(style);
    }

    /** Missing or refused integration leaves the owner's standalone warning unchanged. Server thread only. */
    public static Optional<VillagerWarningPresentation> install(JavaPlugin plugin, MindsChatPresentation style) {
        try {
            if (!plugin.getServer().isPrimaryThread()) { return Optional.empty(); }
            EpicAiVillagersApi api = plugin.getServer().getServicesManager().load(EpicAiVillagersApi.class);
            if (api == null || !api.apiVersion().supports(VillagerContextReader.REQUIRED_API)) { return Optional.empty(); }
            var made = new VillagerWarningPresentation(plugin, api, style);
            if (!made.available()) { return Optional.empty(); }
            var registered = api.warnings().register(VillagerWarningService.HOLDER, made::present);
            if (registered == null || !registered.succeeded()) { return Optional.empty(); }
            made.registration = registered.value().orElseThrow();
            return Optional.of(made);
        } catch (RuntimeException | LinkageError unavailable) {
            plugin.getLogger().warning("Villagers warning presentation unavailable ("
                    + unavailable.getClass().getSimpleName() + "); standalone warnings remain enabled.");
            return Optional.empty();
        }
    }

    private boolean available() {
        return !closed && plugin.isEnabled() && server.isPrimaryThread()
                && server.getPluginManager().isPluginEnabled("EpicAI-Villagers")
                && server.getServicesManager().load(EpicAiVillagersApi.class) == api;
    }

    private void present(VillagerLiteralWarning warning, VillagerWarningDelivery delivery) {
        if (!available()) { return; }
        Player listener = server.getPlayer(warning.listenerId());
        if (listener == null || !listener.isOnline() || !warning.listenerId().equals(listener.getUniqueId())) { return; }
        // This is an owner's literal private warning, independent of the permission to ask a model.
        listener.sendMessage(style.warning(warning.speaker().identityName(), warning.text()));
        delivery.delivered(); // Only an actual synchronous send earns the owner's no-fallback receipt.
    }

    @Override public void close() {
        if (closed) { return; }
        closed = true;
        var owned = registration;
        registration = null;
        if (owned != null) { owned.close(); }
    }
}
