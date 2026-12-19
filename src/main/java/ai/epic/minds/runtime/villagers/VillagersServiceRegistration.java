package ai.epic.minds.runtime.villagers;

import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort;
import ai.epic.minds.runtime.dialogue.ResidentNaturePort;
import ai.epic.minds.runtime.dialogue.ResidentRelationsPort;
import ai.epic.minds.runtime.dialogue.ResidentTravelPort;
import ai.epic.minds.runtime.dialogue.VillageNamePort;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.minds.runtime.ingest.VillageReplayPort;
import ai.epic.minds.runtime.ingest.PrivateDealReplay;
import ai.epic.minds.runtime.ingest.ResidentReplayPort;
import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.minds.runtime.dialogue.ResidentSpeechPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagersApiVersion;
import java.util.function.BooleanSupplier;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Installs the optional Villagers integration once its plugin is available on Paper.
 *
 * <p>{@code ActorMindPlugin} calls this integration boundary on the server thread after its
 * enabled-plugin check, avoiding eager loading of optional Villagers types when absent. It loads
 * Villagers' Bukkit service and requires the one API this plugin is built for
 * ({@link VillagerContextReader#REQUIRED_API}); a Villagers of another major or an older minor is
 * refused whole with one warning line, and nothing of it is registered, so residents then behave
 * as with no Villagers at all. With a supported service it registers every adapter as a Minds-owned
 * port: the read-only {@link VillagerContextReader}; {@link VillagerConversationHolds}, the
 * {@link ResidentHoldPort} behind a conversation's holds; {@link VillagerResidentActions}, the
 * {@link ResidentActionPort} through which a resident is asked to act and {@link VillagerWindowGiftThanks}
 * watches live window deliveries; {@link VillagerVillagePlaces},
 * the {@link VillagePlacesPort} that tells a resident its own village's places, name and nearest
 * neighbour; {@link VillagerRelationsSync}, the {@link ResidentRelationsPort} that hands Villagers
 * each resident's friends and pastimes (API 3.3); {@link VillagerDispositionSync}, the
 * {@link ResidentNaturePort} that hands Villagers
 * each resident's nature; {@link VillagerEncounters}, the {@link ResidentEncounterPort} that reports
 * residents stopped together; {@link VillagerSpeechLines}, the {@link ResidentSpeechPort} that shows
 * their lines over their heads; {@link VillagerVillageNames}, the {@link VillageNamePort} through
 * which a village is described and named; {@link VillagerGiftHistory}, the private accepted-gift reader
 * (window closes from API 6.1, also agreed ground pickups from 6.7); {@link VillagerTraderVisits}, the
 * {@link ResidentTravelPort} that tells a trader's trip and a village's visitors; and
 * {@link VillagerVillageHistory}, the {@link VillageReplayPort} of confirmed village publications.
 * Every capture and request checks that Villagers remains enabled and that the same API instance is
 * still registered. Retained adapters fail closed after provider disable or replacement.
 * Registration is intentionally not automatic after provider reload: reload EpicAI-Minds to bind a
 * new reader. Paper service registrations are removed by EpicAI-Minds' unregisterAll on its own
 * disable.
 */
public final class VillagersServiceRegistration {
    private VillagersServiceRegistration() {
    }

    public static void register(JavaPlugin plugin) {
        try {
            EpicAiVillagersApi api = plugin.getServer().getServicesManager().load(EpicAiVillagersApi.class);
            if (api == null) {
                plugin.getLogger().warning("Villagers registered no API service; village features are off.");
                return;
            }
            VillagersApiVersion version = api.apiVersion();
            if (!version.supports(VillagerContextReader.REQUIRED_API)) {
                plugin.getLogger().warning("Villagers API " + version.major() + "." + version.minor()
                        + " is not the " + VillagerContextReader.REQUIRED_API.major() + "."
                        + VillagerContextReader.REQUIRED_API.minor()
                        + " this build of EpicAI-Minds needs; village features are off.");
                return;
            }
            BooleanSupplier available = () -> plugin.getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")
                    && plugin.getServer().getServicesManager().load(EpicAiVillagersApi.class) == api;
            register(plugin, VillagerContextReader.class, new VillagerContextReader(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentHoldPort.class,
                    new VillagerConversationHolds(api, Bukkit::isPrimaryThread, available));
            VillagerWindowGiftThanks thanks = null;
            if (version.supports(new VillagersApiVersion(6, 1))) {
                thanks = new VillagerWindowGiftThanks(plugin, api, ai.epic.minds.runtime.chat.MindsChatPresentation.from(plugin.getConfig()),
                        available, java.time.Clock.systemUTC());
                plugin.getServer().getPluginManager().registerEvents(thanks, plugin);
            }
            register(plugin, ResidentActionPort.class,
                    new VillagerResidentActions(api, Bukkit::isPrimaryThread, available, thanks));
            register(plugin, VillagePlacesPort.class, new VillagerVillagePlaces(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentNaturePort.class,
                    new VillagerDispositionSync(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentRelationsPort.class,
                    new VillagerRelationsSync(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentEncounterPort.class,
                    new VillagerEncounters(api, Bukkit::isPrimaryThread, available, Bukkit::getCurrentTick));
            if (version.supports(new VillagersApiVersion(6, 5))) {
                register(plugin, ResidentEncounterPort.Participation.class, new VillagerEncounterParticipants(api, Bukkit::isPrimaryThread, available));
            }
            register(plugin, ResidentSpeechPort.class, new VillagerSpeechLines(api, Bukkit::isPrimaryThread, available));
            register(plugin, VillageNamePort.class, new VillagerVillageNames(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentTravelPort.class, new VillagerTraderVisits(api, Bukkit::isPrimaryThread, available));
            register(plugin, VillageReplayPort.class, new VillagerVillageHistory(api, Bukkit::isPrimaryThread, available));
            register(plugin, ResidentReplayPort.class, new VillagerResidentHistory(api, Bukkit::isPrimaryThread, available));
            if (version.supports(new VillagersApiVersion(6, 1))) {
                register(plugin, PrivateDealReplay.Gifts.class, new VillagerGiftHistory(api, Bukkit::isPrimaryThread,
                        available, version.supports(new VillagersApiVersion(6, 7))));
            }
            if (version.supports(new VillagersApiVersion(6, 3))) {
                register(plugin, PrivateDealReplay.Merchants.class, new VillagerMerchantHistory(api, Bukkit::isPrimaryThread, available,
                        version.supports(new VillagersApiVersion(6, 4))));
            }
        } catch (RuntimeException | LinkageError failure) {
            plugin.getLogger().warning("Villagers context integration could not register ("
                    + failure.getClass().getSimpleName() + ").");
        }
    }

    private static <T> void register(JavaPlugin plugin, Class<T> port, T adapter) {
        plugin.getServer().getServicesManager().register(port, adapter, plugin, ServicePriority.Normal);
    }
}
