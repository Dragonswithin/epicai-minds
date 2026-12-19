package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of the operator's {@code /minds} command against mocked Paper types: who may see
 * spend and a resident's nature, what each shows, that neither reaches a model or a conversation,
 * who may see, set and throw away a village's name and which names are refused, and that the
 * executor is taken on install and given back on close. No server is started.
 */
final class MindsOperatorCommandTest {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final Server server = mock(Server.class);
    private final PluginCommand declared = mock(PluginCommand.class);
    private final Player player = mock(Player.class);
    private final UUID playerId = UUID.randomUUID();
    private final UUID entityId = UUID.randomUUID();
    private final UUID characterId = UUID.randomUUID();
    private final AtomicReference<Optional<UUID>> aimed = new AtomicReference<>(Optional.empty());
    private final AtomicReference<Optional<UUID>> asked = new AtomicReference<>();
    private final Logger logger = mock(Logger.class);
    /**
     * Held here because a {@link Location} keeps its world only weakly: a mock referenced from a
     * local alone could be collected mid-test, and {@code getWorld()} then throws "World unloaded".
     */
    private final World world = mock(World.class);
    private MindsOperatorCommand command;

    @BeforeEach
    void installedCommand() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(new org.bukkit.configuration.file.YamlConfiguration());
        when(plugin.getCommand("minds")).thenReturn(declared);
        when(server.isPrimaryThread()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(playerId);
        command = new MindsOperatorCommand(plugin, ignored -> aimed.get(),
                id -> id.equals(entityId) ? ApiResult.success(new VillagerMindContext(UUID.randomUUID(), characterId,
                        "Bob", "farmer", "male", "village", "DAY", Optional.empty(), ApiOutcome.UNAVAILABLE,
                        "resident_not_observed")) : ApiResult.failure(ApiOutcome.NOT_FOUND, "not_resident", "none"),
                subject -> {
                    asked.set(subject);
                    return List.of("Server: $0.0100 of $15.00 today");
                }, 6.5);
        command.install();
    }

    @Test
    void activityReadIsAdminOnlyAndPublishesOnlyExistingCapturedBooleans() {
        command.onCommand(player, declared, "minds", new String[]{"activity", entityId.toString()});
        verify(player).sendMessage(formatted("[EpicAI-Minds] This command needs operator permission."));
        verify(server, never()).getServicesManager();
        var services = mock(org.bukkit.plugin.ServicesManager.class);
        var minds = mock(ai.epic.minds.runtime.ActorMindService.class);
        var detached = mock(ai.epic.minds.runtime.DetachedMind.class);
        when(server.getServicesManager()).thenReturn(services);
        when(services.load(ai.epic.minds.runtime.ActorMindService.class)).thenReturn(minds);
        when(minds.detached()).thenReturn(detached);
        when(player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)).thenReturn(true);
        var activity = new com.google.gson.JsonObject();
        activity.addProperty("craft_in_progress", true);
        activity.addProperty("entity_interaction_in_progress", false);
        activity.addProperty("exchange_in_progress", false);
        activity.addProperty("portal_travel_in_progress", false);
        activity.addProperty("idle", false);
        activity.addProperty("private_request_id", entityId.toString());
        var trip = new com.google.gson.JsonObject();
        trip.addProperty("phase", "boarding"); trip.addProperty("kind", "boat");
        trip.addProperty("private_vehicle_id", entityId.toString()); activity.add("vehicle_trip", trip);
        var body = new com.google.gson.JsonObject();
        body.add("activity", activity);
        when(detached.observedNow(entityId)).thenReturn(Optional.of(body));
        command.onCommand(player, declared, "minds", new String[]{"activity", entityId.toString()});
        verify(player).sendMessage(formatted("[EpicAI-Minds] Activity: craft_in_progress=true"
                + " entity_interaction_in_progress=false exchange_in_progress=false portal_travel_in_progress=false idle=false vehicle_trip_phase=boarding vehicle_trip_kind=boat"));
        verify(detached).observedNow(entityId);
        org.mockito.Mockito.verifyNoMoreInteractions(detached);
        when(detached.observedNow(entityId)).thenReturn(Optional.empty());
        command.onCommand(player, declared, "minds", new String[]{"activity", entityId.toString()});
        verify(player).sendMessage(formatted("[EpicAI-Minds] Activity: UNKNOWN"));
    }

    @Test
    void carriedPhasesRemainLiteralPendingEvidenceInTheExistingActivityRead() {
        var services = mock(org.bukkit.plugin.ServicesManager.class);
        var minds = mock(ai.epic.minds.runtime.ActorMindService.class);
        var detached = mock(ai.epic.minds.runtime.DetachedMind.class);
        when(server.getServicesManager()).thenReturn(services);
        when(services.load(ai.epic.minds.runtime.ActorMindService.class)).thenReturn(minds);
        when(minds.detached()).thenReturn(detached);
        when(player.hasPermission(PaperPlayerDialogue.ADMIN_PERMISSION)).thenReturn(true);
        for (var phase : java.util.List.of(ai.epic.core.api.navigation.VehicleTripPhase.PREPARING_BOAT,
                ai.epic.core.api.navigation.VehicleTripPhase.PLACING_BOAT, ai.epic.core.api.navigation.VehicleTripPhase.RECOVERING_BOAT)) {
            var activity = new com.google.gson.JsonObject();
            for (String field : java.util.List.of("craft_in_progress", "entity_interaction_in_progress",
                    "exchange_in_progress", "portal_travel_in_progress", "idle")) activity.addProperty(field, false);
            var trip = new com.google.gson.JsonObject();
            String literal = phase.name().toLowerCase(java.util.Locale.ROOT);
            trip.addProperty("phase", literal); trip.addProperty("kind", "chest_boat");
            trip.addProperty("private_owner_permission", "NOT_A_RECEIPT"); activity.add("vehicle_trip", trip);
            var body = new com.google.gson.JsonObject(); body.add("activity", activity);
            when(detached.observedNow(entityId)).thenReturn(Optional.of(body));
            command.onCommand(player, declared, "minds", new String[]{"activity", entityId.toString()});
            verify(player).sendMessage(formatted("[EpicAI-Minds] Activity: craft_in_progress=false"
                    + " entity_interaction_in_progress=false exchange_in_progress=false portal_travel_in_progress=false idle=false"
                    + " vehicle_trip_phase=" + literal + " vehicle_trip_kind=chest_boat"));
        }
    }

    @Test
    void usageIsShownOnlyToAdministratorsAndNamesTheCallingPlayer() {
        command.onCommand(player, declared, "minds", new String[]{"usage"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] You do not have permission to view model usage."));
        assertEquals(null, asked.get());

        when(player.hasPermission("epicai.minds.admin")).thenReturn(true);
        command.onCommand(player, declared, "minds", new String[]{"usage"});
        assertEquals(Optional.of(playerId), asked.get());
        verify(player).sendMessage(formatted("[EpicAI-Minds] Server: $0.0100 of $15.00 today"));

        command.onCommand(player, declared, "minds", new String[]{"usage", "Nobody"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] That player is not online."));

        CommandSender console = mock(CommandSender.class);
        when(console.hasPermission("epicai.minds.admin")).thenReturn(true);
        command.onCommand(console, declared, "minds", new String[]{"usage"});
        assertEquals(Optional.empty(), asked.get(), "the console has no line of its own");
    }

    @Test
    void natureShowsAnAdministratorTheAimedResidentsDrawnNature() {
        aimed.set(Optional.of(entityId));
        command.onCommand(player, declared, "minds", new String[]{"nature"});
        verify(player).sendMessage(formatted(
                "[EpicAI-Minds] You do not have permission to view a resident's nature."));

        when(player.hasPermission("epicai.minds.admin")).thenReturn(true);
        command.onCommand(player, declared, "minds", new String[]{"nature"});

        PersonaTraits traits = PersonaTraits.of(characterId);
        verify(player).sendMessage(formatted("[EpicAI-Minds] Bob, farmer. " + traits.nature()));
        verify(player).sendMessage(formatted("[EpicAI-Minds] Gossip " + level(traits.level(PersonaTraits.Trait.GOSSIP))
                + ", discretion " + level(traits.level(PersonaTraits.Trait.DISCRETION)) + ", generosity "
                + level(traits.generosity()) + ", courage " + level(traits.level(PersonaTraits.Trait.COURAGE)) + "."));

        aimed.set(Optional.empty());
        command.onCommand(player, declared, "minds", new String[]{"nature"});
        verify(player).sendMessage(formatted(
                "[EpicAI-Minds] Aim at a resident within 6 blocks before using /minds nature."));
    }

    @Test
    void naturesListsTheResidentsNearAnAdministratorInTheWordsThatDecideTheirTalk() {
        org.bukkit.entity.Mannequin body = mock(org.bukkit.entity.Mannequin.class);
        when(body.getUniqueId()).thenReturn(entityId);
        when(body.getLocation()).thenReturn(new Location(world, 1, 64, 1));
        when(player.getLocation()).thenReturn(new Location(world, 0, 64, 0));
        when(player.getNearbyEntities(48.0, 48.0, 48.0)).thenReturn(List.of(body));
        command.onCommand(player, declared, "minds", new String[]{"natures"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] You do not have permission to list residents."));

        when(player.hasPermission("epicai.minds.admin")).thenReturn(true);
        command.onCommand(player, declared, "minds", new String[]{"natures"});

        String line = ResidentNatures.line(new ResidentStrangers.Candidate(entityId, new VillagerMindContext(
                UUID.randomUUID(), characterId, "Bob", "farmer", "male", "village", "DAY", Optional.empty(),
                ApiOutcome.UNAVAILABLE, "resident_not_observed")));
        verify(player).sendMessage(formatted("[EpicAI-Minds] " + line));
        verify(player).sendMessage(formatted("[EpicAI-Minds] Natures: 1 of 1"));
        assertEquals(null, asked.get(), "no spend or conversation is asked for");

        when(player.getNearbyEntities(128.0, 128.0, 128.0)).thenReturn(List.of(body));
        command.onCommand(player, declared, "minds", new String[]{"natures", "128"});
        verify(player, org.mockito.Mockito.times(2)).sendMessage(formatted("[EpicAI-Minds] " + line));
        for (String reach : new String[]{"7", "161", "far"}) {
            command.onCommand(player, declared, "minds", new String[]{"natures", reach});
        }
        verify(player, org.mockito.Mockito.times(3)).sendMessage(formatted(
                "[EpicAI-Minds] Give the reach as a whole number of blocks from 8 to 160."));
    }

    @Test
    void anythingElseSaysHowToTalkAndTalkingIsNoLongerACommand() {
        command.onCommand(player, declared, "minds", new String[]{"talk", "Hello"});
        command.onCommand(player, declared, "minds", new String[]{"accept"});

        verify(player, org.mockito.Mockito.times(2)).sendMessage(formatted("[EpicAI-Minds] To talk with a "
                + "resident, right-click or use /reply <resident name>, then speak in chat. Operators: /minds usage [player], /minds nature, "
                + "/minds natures [blocks], /minds strangers [blocks], /minds village [name <new name> | rename]."));
        assertEquals(null, asked.get());
    }

    @Test
    void anAdministratorSeesSetsAndThrowsAwayTheNameOfTheVillageTheyStandIn() {
        Villages owner = new Villages();
        MindsOperatorCommand naming = villageCommand(owner);
        command.onCommand(player, declared, "minds", new String[]{"village"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] You do not have permission to name a village."));
        when(player.hasPermission("epicai.minds.admin")).thenReturn(true);

        naming.onCommand(player, declared, "minds", new String[]{"village"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] This village has no name yet. It is given one when "
                + "someone talks with one of its residents."));
        naming.onCommand(player, declared, "minds", new String[]{"village", "rename"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] This village has no name to throw away."));

        naming.onCommand(player, declared, "minds", new String[]{"village", "name", "Pine", "Watch"});
        assertEquals(Optional.of("Pine Watch"), owner.name);
        verify(player).sendMessage(formatted("[EpicAI-Minds] This village is now called Pine Watch."));
        verify(logger).info("Village name: outcome=set code=operator village=north player=" + playerId + " name=Pine Watch");
        naming.onCommand(player, declared, "minds", new String[]{"village"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] This village is called Pine Watch."));

        naming.onCommand(player, declared, "minds", new String[]{"village", "rename"});
        assertEquals(Optional.empty(), owner.name);
        verify(player).sendMessage(formatted("[EpicAI-Minds] Pine Watch is forgotten. This village is given a new "
                + "name the next time someone talks with one of its residents."));
        verify(logger).info("Village name: outcome=cleared code=operator village=north player=" + playerId);
    }

    @Test
    void aNameCodeWouldRefuseIsRefusedFromAnOperatorTooAndNothingHappensOutsideAVillage() {
        Villages owner = new Villages();
        MindsOperatorCommand naming = villageCommand(owner);
        when(player.hasPermission("epicai.minds.admin")).thenReturn(true);

        for (String[] refused : new String[][] {{"village", "name", "dry", "creek"}, {"village", "name", "Dry", "Creek"},
                {"village", "name", "A", "Name", "Of", "Four"}, {"village", "name", "Pine2"}}) {
            naming.onCommand(player, declared, "minds", refused);
        }
        assertEquals(Optional.empty(), owner.name, "lower case, another village's name, four words and a digit");
        verify(player, org.mockito.Mockito.times(4)).sendMessage(formatted("[EpicAI-Minds] That is not a name a "
                + "village can carry: letters only, with single spaces, hyphens or apostrophes, a capital to begin it, at "
                + "most three words and 32 characters, and unlike every other village's."));
        naming.onCommand(player, declared, "minds", new String[]{"village", "names"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] Use /minds village, /minds village name <new name> or "
                + "/minds village rename."));

        owner.refuse = true;
        naming.onCommand(player, declared, "minds", new String[]{"village", "name", "Pinewatch"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] The village's name could not be changed just now."));
        owner.inVillage = false;
        naming.onCommand(player, declared, "minds", new String[]{"village", "name", "Pinewatch"});
        verify(player).sendMessage(formatted("[EpicAI-Minds] You are not standing in a village that can be named "
                + "just now."));
        CommandSender console = mock(CommandSender.class);
        naming.onCommand(console, declared, "minds", new String[]{"village"});
        verify(console).sendMessage(Component.text("[EpicAI-Minds] This command requires a player."));
    }

    @Test
    void theExecutorIsTakenOnInstallAndGivenBackOnClose() {
        CommandExecutor previous = mock(CommandExecutor.class);
        PluginCommand other = mock(PluginCommand.class);
        when(plugin.getCommand("minds")).thenReturn(other);
        when(other.getExecutor()).thenReturn(previous);
        MindsOperatorCommand second = new MindsOperatorCommand(plugin, ignored -> Optional.empty(),
                id -> ApiResult.failure(ApiOutcome.NOT_FOUND, "not_resident", "none"), subject -> List.of(), 6);
        second.install();
        verify(other).setExecutor(second);
        when(other.getExecutor()).thenReturn(second);

        second.close();
        second.close();

        verify(other).setExecutor(previous);
        second.onCommand(player, other, "minds", new String[]{"usage"});
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void priceProofPermissionIsCheckedBeforeOnlineBuyerRead() {
        command.onCommand(player, declared, "minds", new String[] {"priceproof", entityId.toString(),
                playerId.toString(), "minecraft:book"});
        verify(server, never()).getPlayer(any(UUID.class));
    }

    /** A command over a hand-made village owner, with the player standing at the origin of some world. */
    private MindsOperatorCommand villageCommand(Villages owner) {
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(player.getLocation()).thenReturn(new Location(world, 0.5, 64, 0.5));
        when(plugin.getLogger()).thenReturn(logger);
        return new MindsOperatorCommand(plugin, ignored -> aimed.get(),
                id -> ApiResult.failure(ApiOutcome.NOT_FOUND, "not_resident", "none"), subject -> List.of(), 6.5,
                () -> Optional.of(owner), VillageNames.none());
    }

    /** One village, "north", beside another called Dry Creek. */
    private static final class Villages implements VillageNamePort {
        private Optional<String> name = Optional.empty();
        private boolean inVillage = true;
        private boolean refuse;

        @Override
        public Optional<Facts> describe(UUID actorId) {
            return Optional.empty();
        }

        @Override
        public Optional<String> store(String villageKey, String written) {
            return Optional.empty();
        }

        @Override
        public Optional<Standing> villageAt(UUID worldId, double x, double y, double z) {
            return inVillage ? Optional.of(new Standing("north", name, List.of("Dry Creek"))) : Optional.empty();
        }

        @Override
        public boolean rename(String villageKey, Optional<String> newName) {
            if (refuse) {
                return false;
            }
            name = newName;
            return true;
        }
    }

    private static String level(PersonaTraits.Level level) {
        return level.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }
    private static Component formatted(String source) {
        String prefix = "[EpicAI-Minds] ";
        return ai.epic.minds.runtime.chat.MindsChatPresentation.defaults().notice(
                source.startsWith(prefix) ? source.substring(prefix.length()) : source);
    }

}
