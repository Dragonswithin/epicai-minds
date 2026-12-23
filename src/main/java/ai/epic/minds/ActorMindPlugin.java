package ai.epic.minds;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.core.ActorHearingLog;
import ai.epic.minds.llm.BoundedChatLanguageModel;
import ai.epic.minds.llm.ChatProviderSettings;
import ai.epic.minds.llm.ChatTransport;
import ai.epic.minds.llm.DisabledLanguageModel;
import ai.epic.minds.llm.JdkChatTransport;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.memory.CharacterMemorySummary;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.JdbcWorldReset;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.ActorMindSettings;
import ai.epic.minds.runtime.ActorMindStartup;
import ai.epic.minds.runtime.DialogueInstallation;
import ai.epic.minds.runtime.ActorMemoryDatabase;
import ai.epic.minds.runtime.ActorMemoryDatabaseSettings;
import ai.epic.minds.runtime.LanguageModelSettings;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLedger;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.runtime.budget.SpendPacing;
import ai.epic.minds.runtime.budget.SpendStore;
import ai.epic.minds.runtime.budget.SpendTotal;
import ai.epic.minds.runtime.dialogue.FirstWordSettings;
import ai.epic.minds.runtime.dialogue.PlayerDialogueSettings;
import ai.epic.minds.runtime.dialogue.PersonaSettings;
import ai.epic.minds.runtime.dialogue.ResidentNaturePort;
import ai.epic.minds.runtime.dialogue.VillageKnowledge;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.minds.runtime.dialogue.VillageNameSettings;
import ai.epic.minds.runtime.ingest.CoreBlockActivity;
import ai.epic.minds.runtime.ingest.PrivateDealReplay;
import ai.epic.minds.runtime.ingest.CoreEventIngestion;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import ai.epic.minds.runtime.villagers.AttributedResident;
import ai.epic.minds.runtime.villagers.RosterResident;
import ai.epic.minds.runtime.ingest.EventIngestionSettings;
import ai.epic.minds.runtime.ingest.VillageBuildingTalk;
import ai.epic.minds.runtime.ingest.VillageReplayPort;
import ai.epic.minds.runtime.ingest.VillageHistoryReplay;
import ai.epic.minds.runtime.ingest.ResidentReplayPort;
import ai.epic.minds.runtime.ingest.ResidentLifeReplay;
import ai.epic.minds.runtime.villagers.VillagersServiceRegistration;
import ai.epic.minds.runtime.village.VillageTalkSettings;
import ai.epic.minds.runtime.villagers.VillagerContextReader;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import ai.epic.minds.tools.MindsTools;
import ai.epic.minds.tools.ToolSocket;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Registers EpicAI-Minds' LLM and durable character-memory service after database preparation.
 *
 * <p>Enable resolves {@link EpicAiCoreApi}, validates bounded settings and composes
 * {@link ActorMindService} with read-only actor context, PostgreSQL memory and the explicitly
 * configured provider (disabled by default). {@link ActorMindStartup} opens only the versioned character-memory
 * schema off-thread; service registration and the installation of everything that talks return to
 * Paper's main thread. Startup creates no actor and never initializes {@code legacy/}
 * repositories. {@link DialogueInstallation} composes and owns the conversation with a player, the
 * talk between residents, the operator's command and their recurring tasks; this class hands it
 * the settings, the opened storage, the hearing log and the two reads of a Villagers resident.
 * Unless {@code ai-tools.access} is off, as it is by default, enable ends by opening the private
 * socket through which an AI assistant on this computer may read the plugin's state and, with full
 * access, also read what was said in remembered talks and name a village ({@link MindsTools#serve});
 * until the service is registered it says only that the plugin is starting. The plugin runs on without
 * a socket that cannot be opened.
 * When {@code ingestion.enabled} is set and Villagers context is registered, {@link CoreEventIngestion}
 * turns Core's durable event journal into character memories on a repeating server-thread poll;
 * where a memory says where a thing was, this class words the spot from the witness's own village
 * ({@link VillageKnowledge#spot}). With it comes {@link VillageBuildingTalk}: each resident a player
 * talks with may learn, from Core's block log ({@link CoreBlockActivity}), of building in its own
 * village that it did not witness, polled once a second; {@link DialogueInstallation} hands it each
 * turn's resident through this class, so it does nothing while ingestion is off. With ingestion on
 * it replays confirmed resident facts through {@link ResidentLifeReplay} and archives village
 * publications through {@link VillageHistoryReplay}. API 6.1 also replays confirmed private gift receipts
 * through {@link PrivateDealReplay}. These ingestion owners close before storage on disable.
 * With {@code personas.sync-dispositions} on, another recurring task asks the
 * {@link ResidentNaturePort} service every five minutes to hand Villagers the nature of residents
 * it has none for yet.
 * Villagers API 6.x supplies resident identity and context through its registered reader; without it,
 * resident binding and request admission are unavailable rather than inventing identities.
 * Before preparation, enable reads from Core, on the server thread, the replacements of the world
 * the residents live in (the server's main world, by namespaced key); preparation then compares
 * their previous ids with those this plugin has handled and, for any it has not handled,
 * empties every memory, character sheet and event cursor before anything reads them
 * ({@link JdbcWorldReset}; "Automatic on a new world"), logging one warning block
 * with the rows removed.
 * Preparation also reads the stored spend totals of the current day and month into an
 * {@link InferenceBudget}, priced for the selected provider, which the service asks before every
 * model request; its saves run on the memory storage worker. A settings error logs its own message,
 * which names the key and never a secret; other startup failures log their type, a database
 * failure its SQLSTATE, and each the class, method and line of this plugin's code it was raised in,
 * never a message.
 * Provider construction starts no request, model, health probe or warmup operation.
 * Failed preparation closes the provider or its not-yet-transferred transport and initiates
 * asynchronous memory cleanup before propagating the original failure.
 *
 * <p>Paper owns lifecycle calls on its server thread. Disable closes the AI tools' socket first, so
 * that no question reads an owner that is closing, then the dialogue installation
 * (its tasks, then its sessions, releasing their holds), cancels this class's own recurring
 * tasks, unregisters the consumer service and stops admission without waiting for JDBC.
 * Cleanup attempts every owner even if one close fails, then logs a bounded failure type.
 * The memory owner closes the pool on
 * its worker after any in-flight transaction finishes under database deadlines. Late startup
 * cannot register after disable. Old NPC data is not reinterpreted as character identities.
 */
public final class ActorMindPlugin extends JavaPlugin {
    /** {@code budget.pacing}, read on enable before the budget is built. */
    private volatile SpendPacing.Settings spendPacing = SpendPacing.Settings.OFF;
    private ActorMindStartup startup;
    private volatile DialogueInstallation conversations;
    private ai.epic.minds.runtime.villagers.VillagerWarningPresentation warningPresentation;
    private ai.epic.minds.runtime.villagers.VillagerFoundItemPresentation foundItemPresentation;
    private CoreEventIngestion ingestion;
    /** Set on the server thread once ingestion is installed, and read there by every turn. */
    private VillageBuildingTalk villageBuilding;
    private BukkitTask villageBuildingSweeps;
    /** Durable accepted village publications and their historical-recipient projections. */
    private VillageHistoryReplay villageHistory;
    private BukkitTask villageHistoryPolls;
    private final List<PrivateDealReplay> privateDeals = new ArrayList<>();
    private BukkitTask privateDealPolls;
    private ResidentLifeReplay residentLife;
    private BukkitTask residentLifePolls;
    /** Server ticks before the first hand-over of residents' natures, and between later ones (five minutes). */
    private static final long NATURE_SYNC_DELAY_TICKS = 200L;
    private static final long NATURE_SYNC_PERIOD_TICKS = 6_000L;
    private BukkitTask ingestionPolls;
    private BukkitTask natureSyncs;
    /** Opened on the startup worker and read on the server thread once the service is ready. */
    private volatile ActorMemoryDatabase.Storage storage;
    /** What the AI tools answer from while the service is registered; null before and after, read by their threads. */
    private volatile MindsTools.Live answering;
    private ToolSocket tools;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        try {
            ActorMindSettings settings = ActorMindSettings.from(getConfig());
            ActorMemoryDatabaseSettings database = ActorMemoryDatabaseSettings.from(getConfig());
            LanguageModelSettings inference = LanguageModelSettings.from(getConfig(), System::getenv);
            PlayerDialogueSettings dialogue = PlayerDialogueSettings.from(getConfig());
            var replyLength = ai.epic.minds.runtime.dialogue.ReplyLength.from(getConfig());
            EventIngestionSettings events = EventIngestionSettings.from(getConfig());
            SpendLimits spend = SpendLimits.from(getConfig());
            spendPacing = SpendPacing.Settings.from(getConfig());
            PersonaSettings personas = PersonaSettings.from(getConfig());
            VillageNameSettings villageNaming = VillageNameSettings.from(getConfig());
            VillageTalkSettings villageTalking = VillageTalkSettings.from(getConfig());
            EpicAiCoreApi core = getServer().getServicesManager().load(EpicAiCoreApi.class);
            if (core == null || !core.apiVersion().supports(ActorContextReader.REQUIRED_API)) {
                throw new IllegalStateException("EpicAI-Core API " + ActorContextReader.REQUIRED_API.major()
                        + "." + ActorContextReader.REQUIRED_API.minor() + " or a compatible service is required.");
            }
            ActorHearingLog listening = new ActorHearingLog(core, this::playerPositions,
                    () -> getServer().getCurrentTick(), dialogue.hearingRadius(), dialogue.maxHearingActors());
            DialogueInstallation.Settings talking =
                    new DialogueInstallation.Settings(dialogue, personas, villageNaming, villageTalking, inference,
                            FirstWordSettings.from(getConfig()),
                            ai.epic.minds.runtime.dialogue.CachePrewarmSettings.from(getConfig()));
            if (personas.syncDispositions()) {
                // The first pass waits for Villagers to have recorded its residents; later ones pick up replacements.
                natureSyncs = getServer().getScheduler().runTaskTimer(this, this::syncNatures,
                        NATURE_SYNC_DELAY_TICKS, NATURE_SYNC_PERIOD_TICKS);
            }
            // Read here, on the server thread; compared on the startup worker before any memory is read.
            JdbcWorldReset.Report world = residentsWorld(core);
            startup = new ActorMindStartup(
                    () -> prepareService(core, listening, database, settings, inference, spend, replyLength, world),
                    task -> getServer().getScheduler().runTask(this, task),
                    service -> {
                        getServer().getServicesManager().register(
                                ActorMindService.class, service, this, ServicePriority.Normal);
                        if (getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
                            try {
                                VillagersServiceRegistration.register(this);
                                var style = ai.epic.minds.runtime.chat.MindsChatPresentation.from(getConfig());
                                warningPresentation = ai.epic.minds.runtime.villagers.VillagerWarningPresentation.install(this, style).orElse(null);
                                foundItemPresentation = ai.epic.minds.runtime.villagers.VillagerFoundItemPresentation.install(this, style).orElse(null);
                            } catch (LinkageError unavailableApi) {
                                getLogger().warning("Villagers API classes are unavailable; context integration skipped.");
                            }
                        }
                        conversations = DialogueInstallation.install(this, service, core, talking, storage, listening,
                                this::captureResident, entityId -> readVillagers(reader -> reader.captureEntity(entityId)),
                                this::heardInTheVillage);
                        installIngestion(service, core, events);
                        answering = conversations.replies().flatMap(replies -> conversations.villageRenaming().map(villages ->
                                new MindsTools.Live(service, replies, this::rememberedBy, this::roster, villages))).orElse(null);
                        getLogger().info("EpicAI-Minds ready: durable PostgreSQL character memory; inference "
                                + inference.provider().map(provider -> provider.label() + " configured; no startup request.")
                                        .orElse("disabled."));
                    },
                    failure -> {
                        getLogger().severe("Character-memory startup failed; service was not registered ("
                                + describe(failure) + ").");
                        getServer().getPluginManager().disablePlugin(this);
                    });
            startup.start().exceptionally(failure -> {
                getLogger().warning("EpicAI-Minds startup did not activate (" + describe(failure) + ").");
                return null;
            });
            if (isEnabled()) {
                tools = MindsTools.serve(getConfig(), access -> MindsTools.catalog(access, getPluginMeta().getVersion(),
                                getServer(), dialogue, inference, () -> Optional.ofNullable(answering), Clock.systemUTC()),
                        getDataFolder().toPath(), task -> getServer().getScheduler().runTask(this, task), getLogger()).orElse(null);
            }
        } catch (IllegalArgumentException invalid) {
            // Settings validation writes these messages itself: they name a key and carry no secret.
            getLogger().severe("EpicAI-Minds configuration is invalid: " + invalid.getMessage());
            getServer().getPluginManager().disablePlugin(this);
        } catch (RuntimeException failure) {
            getLogger().severe("EpicAI-Minds configuration/service initialization failed ("
                    + failure.getClass().getSimpleName() + ").");
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    /**
     * Has the storage worker count what one character remembers and read a page of it. Any thread.
     *
     * @param talkText whether the text of what was said in a talk, which can hold a player's words, is read too
     */
    CompletableFuture<CharacterMemorySummary> rememberedBy(UUID characterId, boolean talkText, int limit, int offset) {
        ActorMemoryDatabase.Storage opened = storage;
        return opened.memory().runOnStorage(() -> opened.summaries().read(characterId, talkText, limit, offset));
    }

    /**
     * What Core reports of replacements of the world the residents live in: the server's main
     * world, by its namespaced key ({@code minecraft:overworld}), whether or not Villagers is
     * installed, since residents and their villages live there. Core decides replacements before
     * any world loads and keeps every one it has noticed (Core API 3.11,
     * {@link ai.epic.core.api.world.WorldIdentityService#replacements}), so the answer is complete
     * at this plugin's enable; {@link JdbcWorldReset} clears once for any of that world's whose
     * previous id it has not handled. Unread when Core cannot say, and then nothing is cleared.
     */
    private JdbcWorldReset.Report residentsWorld(EpicAiCoreApi core) {
        try {
            List<World> worlds = getServer().getWorlds();
            if (worlds.isEmpty()) {
                return JdbcWorldReset.Report.UNREAD;
            }
            String key = worlds.getFirst().getKey().asString();
            ApiResult<List<ai.epic.core.api.world.WorldReplacement>> read = core.worlds().replacements();
            if (!read.succeeded()) {
                return JdbcWorldReset.Report.UNREAD;
            }
            return JdbcWorldReset.Report.of(key, read.value().orElseThrow().stream()
                    .map(each -> new JdbcWorldReset.Replacement(each.worldKey(), each.previousId(), each.currentId(),
                            each.generation(), each.noticedAt())).toList());
        } catch (RuntimeException | LinkageError unreadable) {
            return JdbcWorldReset.Report.UNREAD;
        }
    }

    /** One warning block when a replaced world emptied the world-bound tables; one line otherwise. */
    private void reportWorld(Optional<JdbcWorldReset.Outcome> found) {
        if (found.isEmpty()) {
            getLogger().warning("World reset: Core's world replacements could not be read, so nothing was cleared.");
            return;
        }
        JdbcWorldReset.Outcome outcome = found.orElseThrow();
        if (outcome.kind() == JdbcWorldReset.Kind.NONE_REPORTED) {
            getLogger().info("World reset: Core reports no replacement of the residents' world; nothing cleared.");
        } else if (outcome.kind() == JdbcWorldReset.Kind.ALREADY_HANDLED) {
            getLogger().info("World reset: every replacement Core reports of the residents' world was handled"
                    + " before; nothing cleared.");
        } else {
            StringBuilder block = new StringBuilder("World reset: ");
            for (JdbcWorldReset.Replacement replaced : outcome.unhandled()) {
                block.append(replaced.worldKey()).append(" was REPLACED (Core generation ").append(replaced.generation())
                        .append(", ").append(replaced.previousId()).append(" -> ")
                        .append(replaced.currentId().map(Object::toString).orElse("unknown")).append(", noticed ")
                        .append(replaced.noticedAt()).append("); ");
            }
            block.append("so every memory, character sheet and event cursor was emptied before anything read them"
                    + ". Rows removed:");
            outcome.cleared().forEach((table, rows) -> block.append("\n  ").append(table).append(": ").append(rows));
            block.append("\n  The spend ledger and schema versions were kept.");
            getLogger().warning(block.toString());
        }
    }

    /**
     * A failure's type, with the SQLSTATE of a database failure, and where in this plugin it was
     * raised (class, method and line); never its message, which a driver may fill with values. A
     * startup at the test server's world reset (2026-11-15 15:06:55) failed "SQLException, SQLSTATE none"
     * once and could not be told apart from the plugin's own schema and resource refusals.
     */
    private static String describe(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return "SQLException, SQLSTATE " + (sql.getSQLState() == null ? "none" : sql.getSQLState())
                        + raisedAt(sql);
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return failure.getClass().getSimpleName() + raisedAt(failure);
    }

    /** The innermost frame of this plugin's own code a failure passed through, or nothing. */
    private static String raisedAt(Throwable failure) {
        for (StackTraceElement frame : failure.getStackTrace()) {
            if (frame.getClassName().startsWith("ai.epic.minds.")) {
                String type = frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1);
                return ", at " + type + "." + frame.getMethodName() + ":" + frame.getLineNumber();
            }
        }
        return "";
    }

    /** Hands Villagers the nature of residents it has none for yet; nothing happens without Villagers. */
    private void syncNatures() {
        try {
            if (!getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
                return;
            }
            ResidentNaturePort natures = getServer().getServicesManager().load(ResidentNaturePort.class);
            int given = natures == null ? 0 : natures.sync();
            if (given > 0) {
                getLogger().info("Gave Villagers stable personality dispositions for " + given + " resident(s).");
            }
        } catch (RuntimeException | LinkageError failure) {
            getLogger().warning("Residents' natures could not be handed to Villagers ("
                    + failure.getClass().getSimpleName() + ").");
        }
    }

    /** Online players' positions: the points residents are listened to around. Server thread. */
    private List<WorldPosition> playerPositions() {
        List<WorldPosition> points = new ArrayList<>();
        for (Player player : getServer().getOnlinePlayers()) {
            Location at = player.getLocation();
            points.add(new WorldPosition(at.getWorld().getUID(), at.getWorld().getKey().asString(),
                    at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch()));
        }
        return points;
    }

    /** Starts journal ingestion only when enabled and Villagers can attribute characters. */
    private void installIngestion(ActorMindService minds, EpicAiCoreApi core, EventIngestionSettings settings) {
        if (!settings.enabled()) {
            return;
        }
        if (getServer().getServicesManager().load(VillagerContextReader.class) == null) {
            getLogger().warning("Core event ingestion is enabled but Villagers context is unavailable; it stays off.");
            return;
        }
        ingestion = new CoreEventIngestion(core.events(), core.trades(), core.worldActions(), minds.detached(), this::residentAt,
                this::witnessedPlace, Bukkit::isPrimaryThread, settings, getLogger(), this::deedStored);
        ingestion.start();
        ingestionPolls = getServer().getScheduler().runTaskTimer(this, ingestion::poll,
                settings.pollIntervalTicks(), settings.pollIntervalTicks());
        villageBuilding = new VillageBuildingTalk(new CoreBlockActivity(core.survey(),
                worldId -> Optional.ofNullable(getServer().getWorld(worldId)).map(world -> world.getKey().asString())),
                this::villageOf, minds.detached(), task -> getServer().getScheduler().runTask(this, task),
                Bukkit::isPrimaryThread, Clock.systemUTC(), getLogger()::info);
        villageBuildingSweeps = getServer().getScheduler().runTaskTimer(this, villageBuilding::sweep, 20L, 20L);
        java.util.function.Predicate<UUID> currentWorld = worldId -> {
            var identities = core.worlds().identities();
            return identities != null && identities.succeeded() && identities.value().stream().flatMap(List::stream)
                    .anyMatch(identity -> identity.worldId().filter(worldId::equals).isPresent());
        };
        registerDealReplay(PrivateDealReplay.Ledger.GIFTS, PrivateDealReplay.Gifts.class, minds, currentWorld);
        registerDealReplay(PrivateDealReplay.Ledger.MERCHANTS, PrivateDealReplay.Merchants.class, minds, currentWorld);
        if (!privateDeals.isEmpty()) {
            privateDealPolls = getServer().getScheduler().runTaskTimer(this,
                    () -> privateDeals.forEach(PrivateDealReplay::poll), settings.pollIntervalTicks(), settings.pollIntervalTicks());
        }
        residentLife = new ResidentLifeReplay(
                () -> Optional.ofNullable(getServer().getServicesManager().load(ResidentReplayPort.class)),
                minds.detached(), task -> getServer().getScheduler().runTask(this, task), Bukkit::isPrimaryThread,
                currentWorld, getLogger()::info);
        residentLifePolls = getServer().getScheduler().runTaskTimer(this, residentLife::poll,
                settings.pollIntervalTicks(), settings.pollIntervalTicks());
        villageHistory = new VillageHistoryReplay(
                () -> Optional.ofNullable(getServer().getServicesManager().load(VillageReplayPort.class)),
                storage.villageHistory(), storage.memory(), minds.detached(),
                task -> getServer().getScheduler().runTask(this, task), Bukkit::isPrimaryThread,
                currentWorld, getLogger()::info);
        villageHistoryPolls = getServer().getScheduler().runTaskTimer(this, villageHistory::poll,
                settings.pollIntervalTicks(), settings.pollIntervalTicks());
    }

    private void registerDealReplay(PrivateDealReplay.Ledger ledger, Class<? extends PrivateDealReplay.Source> port,
                                    ActorMindService minds, java.util.function.Predicate<UUID> currentWorld) {
        var source = getServer().getServicesManager().load(port);
        if (source != null) {
            privateDeals.add(new PrivateDealReplay(ledger, source, minds.detached(), currentWorld,
                    task -> getServer().getScheduler().runTask(this, task), Bukkit::isPrimaryThread, getLogger()::warning));
        }
    }

    /** Tells the talking owners of a blow or building a resident has just remembered, for its first word. Any thread. */
    private void deedStored(UUID actorId, UUID playerId, String topic) {
        DialogueInstallation talking = conversations;
        boolean struck = CoreEventMemoryPolicy.ATTACK_TOPIC.equals(topic);
        if (talking != null && (struck || CoreEventMemoryPolicy.BUILDING_TOPIC.equals(topic))) {
            talking.deedStored(actorId, playerId, struck);
        }
    }

    /** Hands the resident a player is talking with to the village's talk of building, when there is one. */
    private void heardInTheVillage(VillagerMindContext resident) {
        VillageBuildingTalk talk = villageBuilding;
        if (talk != null) {
            talk.want(resident);
        }
    }

    /** The village the resident with this Core actor id lives in, from Villagers; empty while it cannot say. */
    private Optional<VillagePlacesPort.Village> villageOf(UUID actorId) {
        if (!getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
            return Optional.empty();
        }
        VillagePlacesPort villages = getServer().getServicesManager().load(VillagePlacesPort.class);
        return villages == null ? Optional.empty() : villages.villageOf(actorId);
    }

    /**
     * A resident's own word for a spot it witnessed something at, from Villagers' places of its
     * village; empty while Villagers is absent or lost.
     */
    private Optional<String> witnessedPlace(UUID actorId, UUID characterId, double x, double y, double z) {
        if (!getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
            return Optional.empty();
        }
        VillagePlacesPort villages = getServer().getServicesManager().load(VillagePlacesPort.class);
        return villages == null ? Optional.empty()
                : villages.villageOf(actorId).flatMap(village -> VillageKnowledge.spot(village, characterId, x, y, z));
    }

    private ApiResult<AttributedResident> residentAt(UUID actorId, Instant occurredAt) {
        try {
            if (getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
                VillagerContextReader reader = getServer().getServicesManager().load(VillagerContextReader.class);
                if (reader != null) {
                    return reader.residentAt(actorId, occurredAt);
                }
            }
        } catch (RuntimeException | LinkageError unavailableApi) {
            // Missing or replaced provider classes cannot attribute an event.
        }
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable",
                "Villagers resident context is required to attribute events.");
    }

    private ActorMindService prepareService(
            EpicAiCoreApi core, ActorHearingLog listening, ActorMemoryDatabaseSettings database, ActorMindSettings limits,
            LanguageModelSettings inference, SpendLimits spend, ai.epic.minds.runtime.dialogue.ReplyLength replyLength,
            JdbcWorldReset.Report world) {
        try {
            ActorMemoryDatabase.Storage storage = ActorMemoryDatabase.openStorage(database, limits, world);
            this.storage = storage;
            reportWorld(storage.world());
            DurableActorMemory memory = storage.memory();
            LanguageModel model = null;
            ChatTransport untransferredTransport = null;
            try {
                if (inference.provider().isPresent()) {
                    ChatProviderSettings provider = inference.provider().orElseThrow();
                    if(inference.smokeRunId().isPresent()) {
                        try {storage.smokeAllowance().prepare(inference.smokeRunId().orElseThrow());}
                        catch(SQLException failed){throw new CompletionException(failed);}
                    }
                    untransferredTransport = new JdkChatTransport(provider.chatEndpoint());
                    model = new BoundedChatLanguageModel(untransferredTransport, provider.protocol(), provider.admission(),
                            reason -> getLogger().warning("Language model unavailable: " + reason + "."));
                    untransferredTransport = null;
                    if (inference.playerTurnProvider().isPresent()) {
                        // A player's own spoken turn goes to this second model; everything else stays with the first.
                        ChatProviderSettings spoken = inference.playerTurnProvider().orElseThrow();
                        untransferredTransport = new JdkChatTransport(spoken.chatEndpoint());
                        model = new ai.epic.minds.llm.PlayerTurnModel(model, new BoundedChatLanguageModel(
                                untransferredTransport, spoken.protocol(), spoken.admission(),
                                reason -> getLogger().warning("Player-turn language model unavailable: " + reason + ".")));
                        untransferredTransport = null;
                        getLogger().info("Player turns use model " + spoken.modelId() + "; other requests use "
                                + provider.modelId() + ".");
                    }
                    if(inference.smokeRunId().isPresent()) {
                        UUID run=inference.smokeRunId().orElseThrow();
                        model=new ai.epic.minds.llm.SmokeAllowanceModel(model,requestId->memory.runOnStorage(
                                ()->storage.smokeAllowance().reserve(run,requestId)));
                        getLogger().info("Smoke allowance: run="+run+" maximum_paid_requests=1; no automatic refill.");
                    }
                } else {
                    model = new DisabledLanguageModel();
                }
                return new ActorMindService(new ActorContextReader(core, Bukkit::isPrimaryThread, listening::recent),
                        memory, model, Bukkit::isPrimaryThread, limits.maxPendingRequests(), this::captureResident,
                        budget(storage, inference, spend), replyLength);
            } catch (RuntimeException | Error failure) {
                try {
                    if (model != null) {
                        model.close();
                    } else if (untransferredTransport != null) {
                        untransferredTransport.close();
                    }
                } catch (Throwable cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                try {
                    memory.closeAsync().whenComplete((ignored, cleanupFailure) -> {
                        if (cleanupFailure != null) {
                            getLogger().warning("Character-memory startup cleanup failed ("
                                    + cleanupFailure.getClass().getSimpleName() + ").");
                        }
                    });
                } catch (Throwable cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new CompletionException(failure);
        }
    }

    /**
     * Reads this day's and month's stored spend on the startup worker and prices the selected provider.
     * Rows from periods that ended more than two months ago are deleted. A database failure is rethrown
     * unchecked so the caller's cleanup of the provider and memory runs.
     */
    private InferenceBudget budget(ActorMemoryDatabase.Storage storage, LanguageModelSettings inference,
                                   SpendLimits limits) {
        Clock clock = Clock.systemUTC();
        Instant now = clock.instant();
        SpendStore store = storage.spend();
        List<SpendTotal> stored;
        try {
            stored = store.load(SpendLedger.epochDay(now), SpendLedger.monthStart(now));
            store.prune(SpendLedger.monthStart(now) - 62);
        } catch (SQLException failure) {
            throw new CompletionException(failure);
        }
        ModelPricing pricing = inference.provider().map(ChatProviderSettings::pricing).orElse(ModelPricing.FREE);
        ToIntFunction<LanguageModelRequest.Intent> ceiling = inference.provider()
                .<ToIntFunction<LanguageModelRequest.Intent>>map(provider -> provider::maxOutputTokens)
                .orElse(intent -> 1);
        Function<LanguageModelRequest, String> ordinaryWire = inference.provider()
                .<Function<LanguageModelRequest, String>>map(provider -> provider.protocol()::encode)
                .orElse(request -> ""); // No selected provider is unmetered and cannot dispatch.
        // A player's turn is measured as the body its own model is sent, which names that model.
        Function<LanguageModelRequest, String> wireRequest = inference.playerTurnProvider()
                .<Function<LanguageModelRequest, String>>map(spoken -> {
                    Function<LanguageModelRequest, String> spokenWire = spoken.protocol()::encode;
                    return request -> (ai.epic.minds.llm.PlayerTurnModel.applies(request) ? spokenWire : ordinaryWire).apply(request);
                }).orElse(ordinaryWire);
        InferenceBudget budget = new InferenceBudget(limits, spendPacing, stored, pricing, ceiling, wireRequest, clock,
                increments -> storage.memory().runOnStorage(() -> {
                    store.add(increments);
                    return null;
                }), getLogger());
        // Priced by the same rule that routes: a request is charged for the model it is sent to.
        inference.playerTurnProvider().ifPresent(spoken -> {
            InferenceBudget.Rate ordinaryRate = new InferenceBudget.Rate(pricing, ceiling);
            InferenceBudget.Rate spokenRate = new InferenceBudget.Rate(spoken.pricing(), spoken::maxOutputTokens);
            budget.pricedBy(request -> ai.epic.minds.llm.PlayerTurnModel.applies(request) ? spokenRate : ordinaryRate, spokenRate);
        });
        return budget;
    }

    /** Resolves the optional integration on the server thread for each resident admission. */
    private ApiResult<VillagerMindContext> captureResident(UUID actorId) {
        return readVillagers(reader -> reader.capture(actorId));
    }

    /** Every resident Villagers has recorded, for the AI tools. Server thread. */
    private ApiResult<List<RosterResident>> roster() {
        return readVillagers(reader -> reader.roster());
    }

    /** Retained reader availability is rechecked by the reader before any provider call. */
    private <T> ApiResult<T> readVillagers(Function<VillagerContextReader, ApiResult<T>> capture) {
        try {
            if (getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
                VillagerContextReader reader = getServer().getServicesManager().load(VillagerContextReader.class);
                if (reader != null) {
                    return capture.apply(reader);
                }
            }
        } catch (RuntimeException | LinkageError unavailableApi) {
            // Missing or replaced provider classes cannot supply a resident identity.
        }
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable",
                "Villagers resident context is required for this operation.");
    }

    @Override
    public void onDisable() {
        BukkitTask polls = ingestionPolls;
        BukkitTask natures = natureSyncs;
        BukkitTask buildingSweeps = villageBuildingSweeps;
        BukkitTask historyPolls = villageHistoryPolls;
        BukkitTask residentPolls = residentLifePolls;
        BukkitTask dealPolls = privateDealPolls;
        AutoCloseable[] owners = {tools, conversations, warningPresentation, foundItemPresentation, dealPolls == null ? null : dealPolls::cancel,
                () -> { privateDeals.forEach(PrivateDealReplay::close); privateDeals.clear(); },
                residentPolls == null ? null : residentPolls::cancel, residentLife, historyPolls == null ? null : historyPolls::cancel, villageHistory, natures == null ? null : natures::cancel,
                polls == null ? null : polls::cancel, buildingSweeps == null ? null : buildingSweeps::cancel, ingestion,
                () -> getServer().getServicesManager().unregisterAll(this), startup};
        tools = null;
        answering = null;
        conversations = null;
        warningPresentation = null;
        foundItemPresentation = null;
        villageHistory = null;
        villageHistoryPolls = null;
        privateDealPolls = null;
        residentLife = null;
        residentLifePolls = null;
        natureSyncs = null;
        ingestionPolls = null;
        ingestion = null;
        villageBuildingSweeps = null;
        villageBuilding = null;
        startup = null;
        Throwable failure = null;
        for (AutoCloseable owner : owners) {
            if (owner == null) {
                continue;
            }
            try {
                owner.close();
            } catch (Exception | LinkageError cleanupFailure) {
                if (failure == null) {
                    failure = cleanupFailure;
                } else if (failure != cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        }
        if (failure != null) {
            getLogger().warning("EpicAI-Minds shutdown cleanup failed after all owners were attempted ("
                    + failure.getClass().getSimpleName() + ").");
        }
    }
}
