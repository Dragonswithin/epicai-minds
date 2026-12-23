package ai.epic.minds.runtime;

import ai.epic.minds.runtime.review.ConversationJournal;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.core.ActorHearingLog;
import ai.epic.minds.llm.ChatProviderSettings;
import ai.epic.minds.runtime.dialogue.ActionSenses;
import ai.epic.minds.runtime.dialogue.CharacterSheets;
import ai.epic.minds.runtime.dialogue.ConversationActions;
import ai.epic.minds.runtime.dialogue.ConversationHolds;
import ai.epic.minds.runtime.dialogue.ConversationMemoryWriter;
import ai.epic.minds.runtime.dialogue.CachePrewarmSettings;
import ai.epic.minds.runtime.dialogue.FirstWordSettings;
import ai.epic.minds.runtime.dialogue.FirstWords;
import ai.epic.minds.runtime.dialogue.PaperFirstWordSurroundings;
import ai.epic.minds.runtime.dialogue.HeardMusicPort;
import ai.epic.minds.runtime.dialogue.MindsOperatorCommand;
import ai.epic.minds.runtime.dialogue.StatedPriceProof;
import ai.epic.minds.runtime.dialogue.MusicKnowledge;
import ai.epic.minds.runtime.dialogue.HeardMusicMemories;
import ai.epic.minds.runtime.dialogue.PaperPlayerDialogue;
import ai.epic.minds.runtime.dialogue.PaperTalkGestures;
import ai.epic.minds.runtime.dialogue.PersonaSettings;
import ai.epic.minds.runtime.dialogue.PlayerDialogueService;
import ai.epic.minds.runtime.dialogue.PlayerDialogueSettings;
import ai.epic.minds.runtime.dialogue.ReplyDiagnosis;
import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort;
import ai.epic.minds.runtime.dialogue.ResidentRelationsPort;
import ai.epic.minds.runtime.dialogue.ResidentRelationsSync;
import ai.epic.minds.runtime.dialogue.ResidentStrangers;
import ai.epic.minds.runtime.dialogue.ResidentSpeechPort;
import ai.epic.minds.runtime.dialogue.ResidentTravelPort;
import ai.epic.minds.runtime.dialogue.TalkEconomy;
import ai.epic.minds.runtime.dialogue.TurnKnowledge;
import ai.epic.minds.runtime.dialogue.TurnMemories;
import ai.epic.minds.runtime.dialogue.VillageKnowledge;
import ai.epic.minds.runtime.dialogue.VillageNamePort;
import ai.epic.minds.runtime.dialogue.VillageNameSettings;
import ai.epic.minds.runtime.dialogue.VillageNames;
import ai.epic.minds.runtime.dialogue.VillageRenaming;
import ai.epic.minds.runtime.dialogue.VillagePlacesPort;
import ai.epic.minds.runtime.music.NavidromeMusic;
import ai.epic.minds.runtime.village.PaperVillageAudience;
import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.minds.runtime.village.VillageTalk;
import ai.epic.minds.runtime.village.VillageTalkSettings;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.minds.runtime.dialogue.AppointmentKeeper;
import org.bukkit.scheduler.BukkitTask;

/**
 * Everything of the plugin that talks, composed once the mind service is ready, with the
 * recurring tasks that keep it going; closing it stops them in order.
 *
 * <p>{@code ActorMindPlugin} calls {@link #install} on the server thread after it has registered
 * the service and the optional Villagers adapters, and {@link #close} on disable. A player talks
 * by right-click and chat, which {@link PaperTalkGestures} turns into turns;
 * {@link PaperPlayerDialogue} shows both sides to the player and to those near enough to hear;
 * {@link MindsOperatorCommand} is the operator's {@code /minds usage}, {@code /minds nature} and
 * {@code /minds village};
 * and {@link PlayerDialogueService} is the controller that recalls character memory, revalidates
 * publication and has each conversation remembered through {@link ConversationMemoryWriter},
 * whose one request is made outside the conversation. Installation snapshots the item names for
 * that writer so its asynchronous recollection checks do not consult Paper. That request, a sheet's, a village name's
 * and everything a talk between residents asks of the mind service go through its
 * {@link DetachedMind}, which holds no conversation binding. {@link TurnKnowledge} makes each turn's
 * prompt from the resident's village ({@link VillageKnowledge}), the music it can hear
 * ({@link MusicKnowledge}, through {@link NavidromeMusic} while NavidromeCraft is enabled and
 * {@code dialogue.music-enabled} is true), its written sheet
 * ({@link CharacterSheets}, with {@code personas.write-sheets} and a provider) and its memories,
 * passes on what it knows of other players only while {@code dialogue.gossip-enabled} is true,
 * and asks {@link VillageNames} to have a village with no name named (with
 * {@code villages.write-names} and a provider), and hands each turn's resident to the plugin's
 * village-news hook (its talk of building nobody witnessed, while ingestion is on); what a
 * resident asks for talk is priced from Core's economy service through {@link TalkEconomy}. {@link ConversationActions} gets the action port
 * only while {@code dialogue.actions-enabled} is true, with Core's inventory, scene and position
 * reads as its {@link ActionSenses}, and hands each telling a player has paid for to
 * {@link TalkEconomy#sold}, which counts it in Core's economy, and to the memory writer, which
 * keeps its receipt ({@link ConversationMemoryWriter#sold}).
 *
 * <p>With {@code dialogue.speaks-first} on ({@link FirstWordSettings}, off by default), a
 * once-a-second task has {@link FirstWords} look for a permitted player looking at a resident, so
 * that the resident may speak first ({@link PlayerDialogueService#speakFirst}).
 *
 * <p>With {@code dialogue.prewarm-cache} on ({@link CachePrewarmSettings}, off by default) and either the
 * local provider or Claude with {@code inference.claude.prompt-caching}, opening a talk warms the prompt
 * cache for the player's first line ({@link PlayerDialogueService#cachePrewarm}); with the switch on
 * but either of the others missing it stays off and the start line says why.
 *
 * <p>With {@code dialogue.appointments} and actions on, a ten-second task has
 * {@link AppointmentKeeper} ask Villagers for a resident's walk to a meeting it agreed, at its time
 * of day, read from Core's perception of the resident's world.
 *
 * <p>What Villagers does for a conversation reaches these owners only through Minds-owned ports
 * registered as Bukkit services and resolved at every use ({@link #villagers}): a hold
 * ({@link ResidentHoldPort}), a request to act ({@link ResidentActionPort}), the village's places
 * ({@link VillagePlacesPort}) and name ({@link VillageNamePort}), a trader's trip and a village's
 * visitors ({@link ResidentTravelPort}), encounters between residents
 * ({@link ResidentEncounterPort}) and a line over a resident's head ({@link ResidentSpeechPort}).
 * A port that is absent, because Villagers is missing, disabled or older than the feature, is
 * simply empty, and the owner that wanted it does without. So this class needs no optional
 * Villagers type.
 *
 * <p>{@link #replies} lends the AI tools the owner that explains a missing reply
 * ({@link ReplyDiagnosis}), which reads the owners composed here and changes none of them, and
 * {@link #villageRenaming} the owner of a village's name at somebody's word, which
 * {@code /minds village} uses too.
 *
 * <p>With {@code personas.sync-relations} on, {@link ResidentRelationsSync#sync} runs every
 * {@link #RELATIONS_PERIOD_TICKS} on the server thread, whether or not dialogue is enabled, and
 * hands Villagers residents' friends and pastimes through {@link ResidentRelationsPort}.
 *
 * <p>While dialogue is enabled three tasks run on the server thread: {@link PlayerDialogueService#sweep}
 * ends left conversations and renews their holds, {@link ActorHearingLog#poll} every 40 ticks
 * keeps residents near players hearing, and, with {@code village-talk.enabled}, {@link VillageTalk#sweep}
 * puts words to some of the encounters Villagers starts while a player who may talk with
 * residents is within hearing. {@link #close} cancels the tasks before it closes the owners, so
 * no sweep runs against a closed session, attempts every one even after another failed, and then
 * rethrows the first failure with the rest suppressed. It is safe to call twice. An
 * {@link #install} that fails part-way closes what it had made before it rethrows.
 */
public final class DialogueInstallation implements AutoCloseable {
    /**
     * The settings the talking owners are composed from, each parsed by the plugin on enable.
     *
     * @param dialogue the conversation switches and bounds
     * @param personas whether characters get written sheets
     * @param villageNames whether villages get written names
     * @param villageTalk whether and how often residents talk with each other
     * @param inference the selected provider, if any
     * @param firstWords whether and how often residents speak first to players
     * @param prewarm whether and how often opening a talk warms the prompt cache
     */
    public record Settings(PlayerDialogueSettings dialogue, PersonaSettings personas, VillageNameSettings villageNames,
                           VillageTalkSettings villageTalk, LanguageModelSettings inference,
                           FirstWordSettings firstWords, CachePrewarmSettings prewarm) {
        public Settings {
            Objects.requireNonNull(firstWords, "firstWords");
            Objects.requireNonNull(prewarm, "prewarm");
            Objects.requireNonNull(dialogue, "dialogue");
            Objects.requireNonNull(personas, "personas");
            Objects.requireNonNull(villageNames, "villageNames");
            Objects.requireNonNull(villageTalk, "villageTalk");
            Objects.requireNonNull(inference, "inference");
        }
    }

    private ai.epic.minds.runtime.dialogue.AgreementButtons agreementButtons;
    private ai.epic.minds.runtime.dialogue.ConversationApprovals approvals;
    private ai.epic.minds.runtime.dialogue.PaidTalkRecovery paidRecovery;
    private BukkitTask paidReceiptPolls;
    private PaperPlayerDialogue playerDialogue;
    private PaperTalkGestures talkGestures;
    private MindsOperatorCommand operatorCommand;
    private PlayerDialogueService dialogueService;
    private ReplyDiagnosis replies;
    private VillageRenaming villageRenaming;
    private ConversationJournal journal;
    private VillageTalk villageTalk;
    private BukkitTask conversationSweeps;
    private BukkitTask villageTalkSweeps;
    private BukkitTask hearingPolls;
    private BukkitTask musicMemoryPolls;
    private HeardMusicMemories musicMemories;
    /** The once-a-second look for a resident's first word, while {@code dialogue.speaks-first} is on. */
    private BukkitTask firstWordPolls;
    /** Who decides a resident's first word, while {@code dialogue.speaks-first} is on; else null. */
    private volatile FirstWords firstWords;
    /** The five-minute hand-over of residents' relations, while {@code personas.sync-relations} is on. */
    private BukkitTask relationSyncs;
    /** The ten-second look for meetings due, while {@code dialogue.appointments} is on with actions. */
    private BukkitTask appointmentPolls;
    private AppointmentKeeper appointmentKeeper;
    /** Ticks between two passes of {@link ResidentRelationsSync}, and before the first. */
    static final long RELATIONS_PERIOD_TICKS = 6_000L;

    /** Takes ownership of owners and tasks already made; any may be null. For {@link #install} and tests. */
    DialogueInstallation(PaperPlayerDialogue playerDialogue, PaperTalkGestures talkGestures,
                         MindsOperatorCommand operatorCommand, PlayerDialogueService dialogueService,
                         VillageTalk villageTalk, BukkitTask conversationSweeps, BukkitTask villageTalkSweeps,
                         BukkitTask hearingPolls) {
        this.playerDialogue = playerDialogue;
        this.talkGestures = talkGestures;
        this.operatorCommand = operatorCommand;
        this.dialogueService = dialogueService;
        this.villageTalk = villageTalk;
        this.conversationSweeps = conversationSweeps;
        this.villageTalkSweeps = villageTalkSweeps;
        this.hearingPolls = hearingPolls;
    }

    /**
     * Composes the talking owners and starts their tasks. Server thread only.
     *
     * @param storage the opened memory storage, whose persona store keeps written sheets; null
     *     when it is not open, and then no sheet is read or written
     * @param hearing the log of what residents near players hear, polled while dialogue is enabled
     * @param residentByActor Villagers' current resident for a Core actor id
     * @param residentByEntity Villagers' current resident for a body's entity UUID
     * @param villageNews told of the resident at each turn, so that it may learn what its village
     *     has been saying ({@code VillageBuildingTalk}, while ingestion is on); server thread
     */
    public static DialogueInstallation install(JavaPlugin plugin, ActorMindService minds, EpicAiCoreApi core,
                                               Settings settings, ActorMemoryDatabase.Storage storage,
                                               ActorHearingLog hearing,
                                               Function<UUID, ApiResult<VillagerMindContext>> residentByActor,
                                               Function<UUID, ApiResult<VillagerMindContext>> residentByEntity,
                                               Consumer<VillagerMindContext> villageNews) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(minds, "minds");
        Objects.requireNonNull(core, "core");
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(hearing, "hearing");
        Objects.requireNonNull(residentByActor, "residentByActor");
        Objects.requireNonNull(residentByEntity, "residentByEntity");
        Objects.requireNonNull(villageNews, "villageNews");
        PlayerDialogueSettings dialogue = settings.dialogue();
        var chat = ai.epic.minds.runtime.chat.MindsChatPresentation.from(plugin.getConfig());
        Consumer<Runnable> dispatch = task -> plugin.getServer().getScheduler().runTask(plugin, task);
        Consumer<String> log = plugin.getLogger()::info;
        // Each owner is kept as soon as it exists, so a failure part-way still closes what was made.
        DialogueInstallation made = new DialogueInstallation(null, null, null, null, null, null, null, null);
        try {
            DetachedMind detached = minds.detached();
            boolean appointments = dialogue.enabled() && dialogue.appointmentsEnabled() && dialogue.actionsEnabled();
            // Created before the dialogue service, which tells it whether a resident is talking.
            PlayerDialogueService[] talking = new PlayerDialogueService[1];
            AppointmentKeeper keeper = appointments ? new AppointmentKeeper(new AppointmentKeeper.Persistence() {
                @Override public java.util.concurrent.CompletableFuture<List<ai.epic.minds.memory.AppointmentStore.Pending>> pending(Instant now,int offset) {
                    return storage.memory().runOnStorage(() -> storage.appointments().pending(now,256,offset));
                }
                @Override public java.util.concurrent.CompletableFuture<Optional<ai.epic.minds.memory.AppointmentAuthority.Lease>> begin(ai.epic.minds.memory.AppointmentStore.Pending expected) {
                    return storage.memory().runOnStorage(() -> storage.appointments().begin(expected));
                }
                @Override public java.util.concurrent.CompletableFuture<Void> release(ai.epic.minds.memory.AppointmentStore.Pending expected) {
                    return storage.memory().runOnStorage(() -> { storage.appointments().release(expected); return null; });
                }
                @Override public java.util.concurrent.CompletableFuture<Void> resolve(ai.epic.minds.memory.AppointmentStore.Pending expected,
                        ai.epic.minds.memory.AppointmentStore.State outcome,Optional<UUID> requestId) {
                    return storage.memory().runOnStorage(() -> { storage.appointments().resolve(expected,outcome,requestId); return null; });
                }
            }, storage.appointmentAuthority(), dispatch, () -> villagers(plugin, ResidentActionPort.class), actorId -> worldTime(core, actorId),
                    () -> permittedPlayers(plugin), actorId -> talking[0] != null && talking[0].talking(actorId),
                    agreed -> {
                        var resident=residentByActor.apply(agreed.actorId());
                        return resident!=null && resident.succeeded() && resident.value()
                                .filter(value -> value.characterId().equals(agreed.characterId())).isPresent();
                    },
                    Clock.systemUTC(), log) : null;
            made.appointmentKeeper = keeper;
            ConversationMemoryWriter memories = new ConversationMemoryWriter(detached::generateDetached,
                    detached::rememberConversation, log, dialogue.gossipEnabled(), org.bukkit.Registry.ITEM.keyStream()
                            .map(key -> key.getKey().replace('_', ' ')).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                    (character, player) -> detached.recallCharacter(character, TurnMemories.CANDIDATES, Set.of(player)));
            PaperPlayerDialogue playerDialogue = new PaperPlayerDialogue(plugin, core, dialogue, residentByEntity,
                    () -> villagers(plugin, ResidentSpeechPort.class), chat);
            made.playerDialogue = playerDialogue;
            PaperTalkGestures talkGestures = new PaperTalkGestures(plugin, core, dialogue, residentByEntity,
                    () -> villagers(plugin, ResidentActionPort.class));
            made.talkGestures = talkGestures;
            VillageNames names = villageNames(plugin, detached, dispatch, settings, log);
            made.villageRenaming = new VillageRenaming(() -> villagers(plugin, VillageNamePort.class), names, log);
            made.operatorCommand = new MindsOperatorCommand(plugin, talkGestures::aimedResident, residentByEntity,
                    minds::describeSpend, dialogue.maxDistance(), made.villageRenaming,
                    new ResidentStrangers((characterId, playerId) -> detached.recallCharacter(characterId,
                            TurnMemories.CANDIDATES, Set.of(playerId)).thenApply(recalled -> recalled.stream()
                            .anyMatch(memory -> memory.counterpart().filter(playerId::equals).isPresent())), dispatch),
                    new StatedPriceProof(dialogue.actionsEnabled()
                            ? () -> villagers(plugin, ResidentActionPort.class) : Optional::empty));
            ConversationHolds holds = new ConversationHolds(() -> villagers(plugin, ResidentHoldPort.class),
                    Bukkit::isPrimaryThread, dispatch, log);
            TalkEconomy talkEconomy = new TalkEconomy(core.economy(), log);
            if (storage != null) {
                made.paidRecovery = new ai.epic.minds.runtime.dialogue.PaidTalkRecovery(storage.paidTalkOffers(),
                        work -> storage.memory().runOnStorage(() -> { work.run(); return null; }), memories, talkEconomy::sold,
                        () -> villagers(plugin, ResidentActionPort.class), dispatch, Bukkit::isPrimaryThread, Clock.systemUTC(), log);
                var recovery = made.paidRecovery;
                made.paidReceiptPolls = plugin.getServer().getScheduler().runTaskTimer(plugin, recovery::sweep, 40L, 40L);
                if (dialogue.actionsEnabled()) {
                    made.agreementButtons = new ai.epic.minds.runtime.dialogue.AgreementButtons(plugin.getServer(),
                            plugin::isEnabled, chat, Clock.systemUTC());
                    made.approvals = new ai.epic.minds.runtime.dialogue.ConversationApprovals(
                            () -> villagers(plugin, ResidentActionPort.class), made.agreementButtons, recovery,
                            target -> talking[0] == null ? () -> false : talking[0].approvalScope(target), dispatch,
                            (player, message) -> log.accept("Approval outcome: " + message + " player=" + player),
                            Clock.systemUTC());
                    if (dialogue.enabled()) { plugin.getServer().getPluginManager().registerEvents(made.agreementButtons, plugin); }
                }
            }
            ConversationActions actions = new ConversationActions(
                    dialogue.actionsEnabled() ? () -> villagers(plugin, ResidentActionPort.class) : Optional::empty,
                    actorId -> ActionSenses.read(core, actorId), (player, message) -> { }, log, made.approvals,
                    playerDialogue::privateResidentReply);
            if (made.approvals != null) { made.approvals.spokenOutcomes(playerDialogue::privateResidentReply); }
            CharacterSheets sheets = characterSheets(detached, dispatch, settings, storage, log);
            // Stored sheets are in memory before anyone speaks, so a first line carries its persona.
            sheets.preload();
            MusicKnowledge music = dialogue.musicEnabled()
                    ? new MusicKnowledge(() -> heardMusic(plugin), actorId -> bodyPosition(core, actorId))
                    : MusicKnowledge.none();
            PlayerDialogueService dialogueService = new PlayerDialogueService(minds, playerDialogue, dispatch,
                    Bukkit::isPrimaryThread, Clock.systemUTC(), dialogue, memories, holds, actions,
                    new TurnKnowledge(
                            new VillageKnowledge(() -> villagers(plugin, VillagePlacesPort.class),
                                    () -> villagers(plugin, ResidentTravelPort.class),
                                    actorId -> bodyPosition(core, actorId)),
                            sheets, names,
                            music,
                            dialogue.gossipEnabled(), talkEconomy::tariff, villageNews,
                            dialogue.appointmentsEnabled() && dialogue.actionsEnabled(), log), log);
            made.dialogueService = dialogueService;
            made.replies = ReplyDiagnosis.of(dialogueService, minds, dialogue, playerDialogue, residentByActor,
                    residentByEntity, talkGestures);
            if (dialogue.enabled()) {
                log.accept(prewarmLine(settings));
                if (prewarmable(settings)) {
                    dialogueService.cachePrewarm(settings.prewarm(), Clock.systemUTC());
                }
            }
            if (dialogue.enabled()) {
                made.journal = new ConversationJournal(
                        plugin.getDataFolder().toPath().resolve("conversations"), Clock.systemUTC(), plugin.getLogger()::warning);
                dialogueService.recordConversations(made.journal);
                playerDialogue.onNoticeSent(dialogueService::noticeSent);
            }
            talking[0] = dialogueService;
            if (keeper != null) {
                made.appointmentPolls = plugin.getServer().getScheduler().runTaskTimer(plugin, keeper::poll,
                        AppointmentKeeper.POLL_PERIOD_TICKS, AppointmentKeeper.POLL_PERIOD_TICKS);
            }
            made.operatorCommand.install(playerDialogue, dialogueService);
            talkGestures.install(dialogueService);
            if (dialogue.enabled()) {
                made.conversationSweeps = plugin.getServer().getScheduler().runTaskTimer(plugin, dialogueService::sweep,
                        PlayerDialogueService.SWEEP_PERIOD_TICKS, PlayerDialogueService.SWEEP_PERIOD_TICKS);
            }
            if (dialogue.enabled() && settings.villageTalk().enabled()) {
                // Residents are heard as far as a reply to a player is: the hearing radius, or talking distance if larger.
                VillageTalk villageTalk = new VillageTalk(() -> villagers(plugin, ResidentEncounterPort.class),
                        () -> villagers(plugin, ResidentSpeechPort.class),
                        new PaperVillageAudience(plugin.getServer(), core,
                                Math.max(dialogue.maxDistance(), dialogue.hearingRadius())),
                        actorId -> residentByActor.apply(actorId).value(), sheets::known,
                        resident -> music.forResident(resident.actorId(), resident.characterId()),
                        dialogueService::talking, detached,
                        dispatch, Bukkit::isPrimaryThread, Clock.systemUTC(), settings.villageTalk(),
                        dialogue.gossipEnabled(), log);
                dialogueService.encounterConversations(new ai.epic.minds.runtime.dialogue.EncounterConversations(
                        () -> villagers(plugin, ResidentEncounterPort.Participation.class), villageTalk::joinable, villageTalk::joined));
                villageTalk.recordConversations(made.journal);
                made.villageTalk = villageTalk;
                made.villageTalkSweeps = plugin.getServer().getScheduler().runTaskTimer(plugin, villageTalk::sweep,
                        VillageTalk.SWEEP_PERIOD_TICKS, VillageTalk.SWEEP_PERIOD_TICKS);
            }
            if (dialogue.enabled()) {
                made.hearingPolls = plugin.getServer().getScheduler().runTaskTimer(plugin, hearing::poll, 40L, 40L);
            }
            if (dialogue.enabled() && dialogue.musicEnabled() && storage != null
                    && plugin.getConfig().getBoolean("ingestion.enabled", false)) {
                HeardMusicMemories musicMemories = new HeardMusicMemories(hearing::listeningActors,
                        actor -> residentByActor.apply(actor).value().flatMap(resident ->
                                music.observation(actor, resident.characterId())),
                        entry -> detached.rememberObserved(entry.actorId(), entry.memoryIdentity(), entry.source(),
                                entry.summary(), entry.counterpart(), entry.topic()), dispatch,
                        () -> Integer.toUnsignedLong(plugin.getServer().getCurrentTick()), Clock.systemUTC(), log);
                made.musicMemories = musicMemories;
                made.musicMemoryPolls = plugin.getServer().getScheduler().runTaskTimer(plugin, musicMemories::poll, 40L, 40L);
            }
            if (settings.personas().syncRelations()) {
                ResidentRelationsSync relations = new ResidentRelationsSync(
                        () -> villagers(plugin, ResidentRelationsPort.class),
                        characterId -> detached.recallCharacter(characterId, TurnMemories.CANDIDATES, Set.of()),
                        detached::knownPlayers, dispatch, log);
                detached.onMeetingChanges(character -> {
                    Runnable invalidate = () -> relations.meetingChanged(character);
                    if (plugin.getServer().isPrimaryThread()) {
                        invalidate.run();
                    } else {
                        dispatch.accept(invalidate);
                    }
                });
                made.relationSyncs = plugin.getServer().getScheduler().runTaskTimer(plugin, relations::sync,
                        RELATIONS_PERIOD_TICKS, RELATIONS_PERIOD_TICKS);
            }
            if (dialogue.enabled() && settings.firstWords().enabled()) {
                PaperFirstWordSurroundings surroundings = new PaperFirstWordSurroundings(plugin.getServer(), core,
                        dialogue.maxDistance());
                FirstWords firstWords = new FirstWords(dialogueService, () -> permittedPlayers(plugin),
                        surroundings::lookedAt, residentByEntity, talkGestures::residentBody, surroundings,
                        sheets::prefetch, settings.firstWords(), Clock.systemUTC(), log);
                made.firstWords = firstWords;
                made.firstWordPolls = plugin.getServer().getScheduler().runTaskTimer(plugin, firstWords::poll,
                        PlayerDialogueService.SWEEP_PERIOD_TICKS, PlayerDialogueService.SWEEP_PERIOD_TICKS);
                log.accept(FirstWords.startLine(settings.firstWords(), dialogue.maxDistance()));
            } else if (dialogue.enabled()) {
                log.accept("First words: off");
            }
            return made;
        } catch (RuntimeException | Error failure) {
            try {
                made.close();
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    /**
     * Tells of a blow or building a resident has just remembered of a player, so that with
     * {@code dialogue.speaks-first} on it may speak of it. Any thread.
     *
     * @param struck true for a blow, false for blocks placed and broken beside it
     */
    public void deedStored(UUID actorId, UUID playerId, boolean struck) {
        FirstWords words = firstWords;
        if (words != null) {
            words.witnessed(actorId, playerId, struck);
        }
    }

    /** The owner that explains why a player gets no reply; empty once this is closed. Server thread. */
    public Optional<ReplyDiagnosis> replies() {
        return Optional.ofNullable(replies);
    }

    /** The owner that names a village at somebody's word; empty once this is closed. Server thread. */
    public Optional<VillageRenaming> villageRenaming() {
        return Optional.ofNullable(villageRenaming);
    }

    /** The online players who hold the talk permission: the only ones a resident may speak first to. Server thread. */
    private static List<UUID> permittedPlayers(JavaPlugin plugin) {
        List<UUID> permitted = new ArrayList<>();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)) {
                permitted.add(player.getUniqueId());
            }
        }
        return permitted;
    }

    /**
     * The owner that reads and has written each character's sheet, on the memory storage worker and
     * outside any conversation; one that does nothing when sheets are switched off, storage is not
     * open or no provider is selected.
     */
    private static CharacterSheets characterSheets(DetachedMind detached, Consumer<Runnable> dispatch, Settings settings,
                                                   ActorMemoryDatabase.Storage storage, Consumer<String> log) {
        Optional<String> model = settings.inference().provider().map(ChatProviderSettings::modelId);
        if (!settings.personas().writeSheets() || storage == null || model.isEmpty()) {
            return CharacterSheets.none();
        }
        return new CharacterSheets(
                character -> storage.memory().runOnStorage(() -> storage.personas().load(character)),
                limit -> storage.memory().runOnStorage(() -> storage.personas().newest(limit)),
                (character, sheet) -> storage.memory().runOnStorage(
                        () -> storage.personas().save(character, sheet, model.orElseThrow(), Instant.now())),
                detached::generateDetached, dispatch, Bukkit::isPrimaryThread, System::currentTimeMillis, log);
    }

    /**
     * The owner that has a village without a name named by a model, outside any conversation; one
     * that names nothing when naming is switched off or no provider is selected.
     */
    private static VillageNames villageNames(JavaPlugin plugin, DetachedMind detached, Consumer<Runnable> dispatch,
                                             Settings settings, Consumer<String> log) {
        if (!settings.villageNames().writeNames() || settings.inference().provider().isEmpty()) {
            return VillageNames.none();
        }
        return new VillageNames(() -> villagers(plugin, VillageNamePort.class), detached::generateDetached, dispatch,
                Bukkit::isPrimaryThread, System::currentTimeMillis, log);
    }

    /**
     * The port Villagers' adapter registered under this type, resolved now: empty while Villagers
     * is absent, disabled or older than the feature the port stands for.
     */
    private static <T> Optional<T> villagers(JavaPlugin plugin, Class<T> port) {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("EpicAI-Villagers")) {
            return Optional.empty();
        }
        return Optional.ofNullable(plugin.getServer().getServicesManager().load(port));
    }

    /**
     * The music plugin's port while NavidromeCraft is enabled, and empty otherwise, so that
     * residents then hear no music. The adapter is the one class that names that plugin's types and
     * is first touched here, behind the check.
     */
    private static Optional<HeardMusicPort> heardMusic(JavaPlugin plugin) {
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("NavidromeCraft")) {
                return Optional.empty();
            }
            return Optional.of(new NavidromeMusic(plugin.getServer()));
        } catch (LinkageError unavailableApi) {
            return Optional.empty();
        }
    }

    /** The day time of the world a resident's body stands in, as Core perceives it. Server thread only. */
    private static Optional<Long> worldTime(EpicAiCoreApi core, UUID actorId) {
        ApiResult<EnvironmentSnapshot> environment = core.perception().environment(new ActorId(actorId));
        return environment != null && environment.succeeded()
                ? Optional.of(environment.value().orElseThrow().worldTime()) : Optional.empty();
    }

    /** Where Core says an actor's body stands now. Server thread only. */
    private static Optional<WorldPosition> bodyPosition(EpicAiCoreApi core, UUID actorId) {
        ApiResult<PhysicalStateSnapshot> physical = core.state().physical(new ActorId(actorId));
        return physical != null && physical.succeeded()
                ? Optional.of(physical.value().orElseThrow().position()) : Optional.empty();
    }

    /**
     * Whether the prompt cache can be warmed: the switch, and a provider that caches prompts: Claude with
     * its prompt caching, or the local llama.cpp server, whose slots keep their prompt's KV cache.
     */
    static boolean prewarmable(Settings settings) {
        return settings.prewarm().enabled() && settings.inference().provider()
                .filter(provider -> provider instanceof ai.epic.minds.llm.ClaudeSettings claude && claude.promptCaching()
                        || provider instanceof ai.epic.minds.llm.LocalChatSettings)
                .isPresent();
    }

    /** The start line: {@code Cache prewarm: on per_hour=<n>}, {@code off}, or off and why. */
    static String prewarmLine(Settings settings) {
        if (prewarmable(settings)) {
            return "Cache prewarm: on per_hour=" + settings.prewarm().perHour();
        }
        return settings.prewarm().enabled()
                ? "Cache prewarm: off (needs local-chat, or claude with inference.claude.prompt-caching)"
                : "Cache prewarm: off";
    }

    /**
     * Cancels the recurring tasks, then closes the owners. Every one is attempted; the first
     * failure is rethrown afterwards with the others suppressed. A second call does nothing.
     */
    @Override
    public void close() {
        BukkitTask receiptPolls = paidReceiptPolls;
        var approvalOwner = approvals;
        var buttonOwner = agreementButtons;
        var recoveryOwner = paidRecovery;
        paidReceiptPolls = null; approvals = null; agreementButtons = null; paidRecovery = null;
        BukkitTask villageSweeps = villageTalkSweeps;
        BukkitTask listening = hearingPolls;
        BukkitTask musicPolls = musicMemoryPolls;
        HeardMusicMemories musicMemoryOwner = musicMemories;
        musicMemoryPolls = null;
        musicMemories = null;
        BukkitTask sweeps = conversationSweeps;
        BukkitTask firstWordLooks = firstWordPolls;
        BukkitTask relationPasses = relationSyncs;
        BukkitTask meetingLooks = appointmentPolls;
        AppointmentKeeper meetingOwner = appointmentKeeper;
        appointmentKeeper = null;
        appointmentPolls = null;
        relationSyncs = null;
        firstWordPolls = null;
        firstWords = null;
        AutoCloseable[] owners = {receiptPolls == null ? null : receiptPolls::cancel, approvalOwner, buttonOwner, recoveryOwner,
                musicPolls == null ? null : musicPolls::cancel, musicMemoryOwner,
                meetingLooks == null ? null : meetingLooks::cancel, meetingOwner,
                relationPasses == null ? null : relationPasses::cancel,
                firstWordLooks == null ? null : firstWordLooks::cancel,
                villageSweeps == null ? null : villageSweeps::cancel, villageTalk,
                listening == null ? null : listening::cancel, sweeps == null ? null : sweeps::cancel,
                talkGestures, operatorCommand, playerDialogue, dialogueService, journal};
        journal = null;
        villageTalkSweeps = null;
        villageTalk = null;
        hearingPolls = null;
        conversationSweeps = null;
        talkGestures = null;
        operatorCommand = null;
        playerDialogue = null;
        dialogueService = null;
        replies = null;
        villageRenaming = null;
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
        if (failure instanceof RuntimeException unchecked) {
            throw unchecked;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            // No owner declares a checked failure; one that threw it anyway is still reported.
            throw new IllegalStateException("A dialogue owner failed to close.", failure);
        }
    }
}
