package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorKind;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.SightLine;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StateService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicesManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for EpicAI-Minds' Paper capture and publication boundary using mocked APIs.
 *
 * <p>No Paper server, world, model, database, socket or scheduler worker is started. These checks
 * exercise consumer rejection of stale identity/body/proximity evidence, that an examination names the
 * same rule the capture stops at, the presence read that
 * ends a conversation, and who is shown each side of a conversation: the player, the other
 * players holding the talk permission within overhearing of the resident, and over the resident's
 * head the same players. They do not test Core or Villagers implementations, and what a player
 * does to talk is checked in {@link PaperTalkGesturesTest}.
 */
final class PaperPlayerDialogueTest {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final Server server = mock(Server.class);
    private final PluginManager plugins = mock(PluginManager.class);
    private final ServicesManager services = mock(ServicesManager.class);
    private final EpicAiCoreApi core = mock(EpicAiCoreApi.class);
    private final ActorService actors = mock(ActorService.class);
    private final StateService states = mock(StateService.class);
    private final PerceptionService perception = mock(PerceptionService.class);
    private final ActorSnapshot actor = mock(ActorSnapshot.class);
    private final PhysicalStateSnapshot physical = mock(PhysicalStateSnapshot.class);
    private final Player player = mock(Player.class);
    private final Mannequin body = mock(Mannequin.class);
    private final World world = mock(World.class);
    private final UUID playerId = UUID.randomUUID();
    private final UUID entityId = UUID.randomUUID();
    private final UUID characterId = UUID.randomUUID();
    private final UUID worldId = UUID.randomUUID();
    private final ActorId actorId = ActorId.random();
    private final AtomicReference<ApiResult<VillagerMindContext>> resident = new AtomicReference<>();
    private final AtomicInteger residentReads = new AtomicInteger();
    private PaperPlayerDialogue adapter;

    private final ai.epic.minds.runtime.chat.MindsChatPresentation chat = chatStyle();
    private static ai.epic.minds.runtime.chat.MindsChatPresentation chatStyle() {
        var config = new org.bukkit.configuration.MemoryConfiguration(); config.set("chat.overheard-display", "chat");
        return ai.epic.minds.runtime.chat.MindsChatPresentation.from(config);
    }

    @BeforeEach
    void currentVisibleBody() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("PaperPlayerDialogueTest"));
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getServicesManager()).thenReturn(services);
        when(plugins.isPluginEnabled("EpicAI-Core")).thenReturn(true);
        when(services.load(EpicAiCoreApi.class)).thenReturn(core);
        when(server.getCurrentTick()).thenReturn(123);
        when(server.getPlayer(playerId)).thenReturn(player);
        when(server.getEntity(entityId)).thenReturn(body);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.getName()).thenReturn("Sam");
        when(player.isOnline()).thenReturn(true);
        when(player.isValid()).thenReturn(true);
        when(player.isInWorld()).thenReturn(true);
        when(player.hasPermission("epicai.minds.talk")).thenReturn(true);
        when(player.getWorld()).thenReturn(world);
        when(player.getLocation()).thenReturn(new Location(world, 1, 64, 0));
        when(player.getEyeLocation()).thenReturn(new Location(world, 1, 65.62, 0));
        when(world.getKey()).thenReturn(NamespacedKey.minecraft("overworld"));
        when(body.getUniqueId()).thenReturn(entityId);
        when(body.isValid()).thenReturn(true);
        when(body.isInWorld()).thenReturn(true);
        when(body.getWorld()).thenReturn(world);
        when(world.getUID()).thenReturn(worldId);
        when(core.actors()).thenReturn(actors);
        when(core.state()).thenReturn(states);
        when(core.perception()).thenReturn(perception);
        when(perception.sightLine(any(), any())).thenReturn(ApiResult.success(new SightLine(true, 1.0, 2)));
        when(actors.snapshot(actorId)).thenReturn(ApiResult.success(actor));
        when(actor.actorId()).thenReturn(actorId);
        when(actor.kind()).thenReturn(ActorKind.MANNEQUIN);
        when(actor.bindingAvailable()).thenReturn(true);
        when(actor.lifecycleState()).thenReturn(ActorLifecycleState.ACTIVE);
        when(actor.providerKey()).thenReturn(ActorProviderKey.paperMannequin(entityId));
        when(states.physical(actorId)).thenReturn(ApiResult.success(physical));
        when(physical.actorId()).thenReturn(actorId);
        when(physical.position()).thenReturn(position(worldId, 0));
        when(physical.health()).thenReturn(20.0);
        when(physical.capturedTick()).thenReturn(123L);
        resident.set(ApiResult.success(resident(characterId, "Bob")));
        adapter = new PaperPlayerDialogue(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6), id -> {
            assertEquals(entityId, id);
            residentReads.incrementAndGet();
            return resident.get();
        }, chat);
    }

    @Test
    void theChatStartIsOnePrivateNoticeForTheClickingPlayerAndNeverOverhead() {
        DialogueTarget target = new DialogueTarget(actorId.value(),characterId,entityId,playerId,"Sam","Kate");
        Player bystander = mock(Player.class);
        when(server.getOnlinePlayers()).thenAnswer(call -> List.of(player,bystander));
        adapter.opened(target);
        verify(player).sendMessage(chat.notice("Chat with Kate started."));
        verify(bystander, never()).sendMessage(any(Component.class));
        verify(bystander, never()).sendActionBar(any(Component.class));
        verify(server, never()).getOnlinePlayers();
    }

    @Test
    void directedGreetingAndPrivateGiftReplyOnlyReachTheirIntendedPlayersChat() {
        ResidentSpeechPort speech = mock(ResidentSpeechPort.class);
        when(speech.maxCharacters()).thenReturn(80);
        when(speech.say(any(), any(), anyInt(), any())).thenReturn(true);
        var shown = new PaperPlayerDialogue(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6),
                id -> resident.get(), () -> Optional.of(speech), chat);
        var target = shown.capture(playerId, entityId).value().orElseThrow();
        Player bystander = listener(3, true);
        var words = "Have you seen the sheep?";
        var line = chat.resident(target.residentName(), target.playerName(), words, false);
        assertTrue(shown.publish(target, words, List.of(bystander.getUniqueId()), java.util.Set.of(playerId)));
        verify(player).sendMessage(line);
        String thanks = "Thank you for the stone axe!";
        assertTrue(shown.privateResidentReply(target, thanks));
        verify(player).sendMessage(chat.resident(target.residentName(), target.playerName(), thanks, false));
        verify(bystander, never()).sendMessage(any(Component.class));
        verify(speech, times(1)).say(any(), any(), anyInt(), any());
        when(player.hasPermission("epicai.minds.talk")).thenReturn(false);
        assertFalse(shown.privateResidentReply(target, words));
        verify(player, times(1)).sendMessage(line);
    }

    @Test
    void aCrouchingVisitorMustBeVisibleToThisResident() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        assertFalse(adapter.seesPlayerCrouching(target));
        when(player.isSneaking()).thenReturn(true);
        assertTrue(adapter.seesPlayerCrouching(target));
        when(perception.sightLine(any(), any())).thenReturn(ApiResult.success(new SightLine(false, 0, 2)));
        assertFalse(adapter.seesPlayerCrouching(target));
    }

    @Test
    void aSharedParticipantGetsChatAndACapturedBystanderGetsOnlyTheBubbleEvenWithLegacyChatConfig() {
        ResidentSpeechPort speech = mock(ResidentSpeechPort.class);
        when(speech.maxCharacters()).thenReturn(80);
        when(speech.say(any(), any(), anyInt(), any())).thenReturn(true);
        var shown = new PaperPlayerDialogue(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6),
                id -> resident.get(), () -> Optional.of(speech), chat);
        var target = shown.capture(playerId, entityId).value().orElseThrow();
        Player participant = listener(3, true);
        Player bystander = listener(4, true);
        Player late = listener(2, true);
        List<UUID> listeners = List.of(participant.getUniqueId(), bystander.getUniqueId());
        var participants = java.util.Set.of(playerId, participant.getUniqueId());
        var echoed = new java.util.HashSet<UUID>();
        var answered = new java.util.HashSet<UUID>();
        shown.said(target, "Is the lane safe?", listeners, participants, echoed::add);
        assertTrue(shown.publish(target, "The path is narrow.", listeners, participants, answered::add));
        assertEquals(java.util.Set.of(participant.getUniqueId()), echoed);
        assertEquals(java.util.Set.of(participant.getUniqueId()), answered);
        verify(player).sendMessage(chat.resident("Bob", "Sam", "The path is narrow.", false));
        verify(participant).sendMessage(chat.resident("Bob", "Sam", "The path is narrow.", false));
        verify(speech).say(actorId.value(), "The path is narrow.", 60,
                List.of(playerId, participant.getUniqueId(), bystander.getUniqueId()));
        verify(bystander, never()).sendMessage(any(Component.class));
        verify(bystander, never()).sendActionBar(any(Component.class));
        verify(late, never()).sendMessage(any(Component.class));
    }

    @Test
    void aPublicationWithNoPrivateRecipientsSucceedsOnlyWhenTheOverheadPageIsAccepted() {
        var config = new org.bukkit.configuration.MemoryConfiguration();
        config.set("chat.overheard-display", "action bar");
        ResidentSpeechPort speech = mock(ResidentSpeechPort.class);
        when(speech.maxCharacters()).thenReturn(80);
        when(speech.say(any(), any(), anyInt(), any())).thenReturn(false, true);
        var shown = new PaperPlayerDialogue(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6),
                id -> resident.get(), () -> Optional.of(speech), ai.epic.minds.runtime.chat.MindsChatPresentation.from(config));
        var target = shown.capture(playerId, entityId).value().orElseThrow();
        assertFalse(shown.publish(target, "Good morning.", List.of(), java.util.Set.of()));
        assertTrue(shown.publish(target, "Good morning.", List.of(), java.util.Set.of()));
        verify(speech, times(2)).say(actorId.value(), "Good morning.", 60, List.of(playerId));
        verify(player, never()).sendMessage(any(Component.class));
        verify(player, never()).sendActionBar(any(Component.class));
    }

    @Test
    void walkAwayNoticeReachesOnlyThePrivateChat() {
        adapter.notice(playerId, "You and Bob are too far apart now, so the conversation has ended.");
        verify(player).sendMessage(chat.notice("You and Bob are too far apart now, so the conversation has ended."));
        verify(player, never()).sendActionBar(any(Component.class));
    }

    @Test
    void captureUsesDistinctActorCharacterBodyAndPlayerIdentities() {
        assertEquals(new DialogueTarget(actorId.value(), characterId, entityId, playerId, "Sam", "Bob"),
                adapter.capture(playerId, entityId).value().orElseThrow());
        verify(states).physical(actorId);
        verify(actor, never()).position();
    }

    @Test
    void offThreadCaptureTouchesNoWorldOrProvider() {
        when(server.isPrimaryThread()).thenReturn(false);

        assertEquals("server_thread_required", adapter.capture(playerId, entityId).code());
        assertEquals(0, residentReads.get());
        verifyNoInteractions(player, body, core, actors, states);
    }

    @Test
    void staleCoreServiceIsRejectedBeforeReadingWorld() {
        when(services.load(EpicAiCoreApi.class)).thenReturn(mock(EpicAiCoreApi.class));

        assertFalse(adapter.capture(playerId, entityId).succeeded());
        verifyNoInteractions(player, body, core);
    }

    @Test
    void cachedVillagersBodyCannotAuthorizeDifferentCurrentCoreBody() {
        when(actor.providerKey()).thenReturn(ActorProviderKey.paperMannequin(UUID.randomUUID()));

        assertEquals("player_dialogue_body_unavailable", adapter.capture(playerId, entityId).code());
        verifyNoInteractions(states);
    }

    @Test
    void unavailablePhysicalStateNeverUsesRetainedRegistryPosition() {
        when(states.physical(actorId)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body"));

        assertFalse(adapter.capture(playerId, entityId).succeeded());
        verify(actor, never()).position();
    }

    @Test
    void stalePhysicalTickAndDeadHealthCannotAuthorizePublication() {
        when(physical.capturedTick()).thenReturn(122L);
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(physical.capturedTick()).thenReturn(123L);
        when(physical.health()).thenReturn(0.0);
        assertFalse(adapter.capture(playerId, entityId).succeeded());
    }

    @Test
    void differentWorldExcessDistanceAndLostSightFailClosed() {
        when(physical.position()).thenReturn(position(UUID.randomUUID(), 0));
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(physical.position()).thenReturn(position(worldId, 8));
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(physical.position()).thenReturn(position(worldId, 0));
        when(perception.sightLine(any(), any())).thenReturn(ApiResult.success(new SightLine(false, 1.0, 2)));
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(perception.sightLine(any(), any())).thenReturn(
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "sight_line_chunk_unloaded", "Unloaded"));
        assertFalse(adapter.capture(playerId, entityId).succeeded());
    }

    @Test
    void unboundSimulatedAndDeadBodiesAreRejected() {
        when(actor.bindingAvailable()).thenReturn(false);
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(actor.bindingAvailable()).thenReturn(true);
        when(actor.lifecycleState()).thenReturn(ActorLifecycleState.SIMULATED);
        assertFalse(adapter.capture(playerId, entityId).succeeded());
        when(actor.lifecycleState()).thenReturn(ActorLifecycleState.ACTIVE);
        when(body.isDead()).thenReturn(true);
        assertFalse(adapter.capture(playerId, entityId).succeeded());
    }

    /** One change to the world the fixture sets up, and the rule that then stands in the way. */
    private record Broken(String rule, String seen, Runnable change) {
    }

    @Test
    void anExaminationNamesTheVeryRuleThatStopsTheCaptureAndWhatItSaw() {
        List<Broken> changes = List.of(
                new Broken("core_running", "a plugin that is off, or another EpicAI-Core service than this plugin started with",
                        () -> when(services.load(EpicAiCoreApi.class)).thenReturn(null)),
                new Broken("player_online", "not online", () -> when(server.getPlayer(playerId)).thenReturn(null)),
                new Broken("player_alive", "dead", () -> when(player.isDead()).thenReturn(true)),
                new Broken("permission", "epicai.minds.talk is false",
                        () -> when(player.hasPermission("epicai.minds.talk")).thenReturn(false)),
                new Broken("resident_body", "no loaded body", () -> when(server.getEntity(entityId)).thenReturn(null)),
                new Broken("resident_body", "a dead body", () -> when(body.isDead()).thenReturn(true)),
                new Broken("resident_known", "villagers_resident_not_found", () -> resident.set(ApiResult.failure(
                        ApiOutcome.NOT_FOUND, "villagers_resident_not_found", "No recorded resident."))),
                new Broken("resident_settled", "resident_replacing", () -> resident.set(ApiResult.success(
                        new VillagerMindContext(actorId.value(), characterId, "Bob", "farmer", "male", "village", "DAY",
                                Optional.empty(), ApiOutcome.UNAVAILABLE, "resident_replacing")))),
                new Broken("body_bound", "a body that is not bound to the resident",
                        () -> when(actor.bindingAvailable()).thenReturn(false)),
                new Broken("body_current", "health 20.0, read 1 ticks ago", () -> when(physical.capturedTick()).thenReturn(122L)),
                new Broken("distance", "9.0 blocks apart; the limit is 6.0",
                        () -> when(physical.position()).thenReturn(position(worldId, 10))),
                new Broken("distance", "in different worlds; the limit is 6.0",
                        () -> when(physical.position()).thenReturn(position(UUID.randomUUID(), 0))),
                new Broken("line_of_sight", "not clear", () -> when(perception.sightLine(any(), any()))
                        .thenReturn(ApiResult.success(new SightLine(false, 1.0, 2)))));
        for (Broken broken : changes) {
            currentVisibleBody();
            when(player.isDead()).thenReturn(false);
            when(body.isDead()).thenReturn(false);
            ParticipantCapture.Examination whole = adapter.examine(playerId, entityId, true);
            assertTrue(whole.refusal().isEmpty() && whole.findings().stream().allMatch(ParticipantCapture.Finding::met));
            assertEquals(12, whole.findings().size());
            assertTrue(adapter.capture(playerId, entityId).succeeded());
            broken.change().run();

            ParticipantCapture.Examination stopped = adapter.examine(playerId, entityId, true);
            ParticipantCapture.Finding last = stopped.findings().getLast();
            assertEquals(broken.rule(), last.rule());
            assertFalse(last.met(), broken.rule());
            assertEquals(broken.seen(), last.seen());
            assertTrue(stopped.findings().stream().limit(stopped.findings().size() - 1).allMatch(ParticipantCapture.Finding::met));
            assertEquals(Optional.of(adapter.capture(playerId, entityId).code()), stopped.refusal(), broken.rule());
        }
        assertEquals("line_of_sight", changes.getLast().rule());
        assertTrue(adapter.examine(playerId, entityId, false).refusal().isEmpty(), "an open conversation needs no sight");
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void anExaminationOfAResidentWithoutABodyOrOffTheServerThreadReadsNoFurther() {
        ParticipantCapture.Finding body = adapter.examine(playerId, null, true).findings().getLast();
        assertEquals("resident_body", body.rule());
        assertEquals("no loaded body", body.seen());
        assertEquals(0, residentReads.get());

        when(server.isPrimaryThread()).thenReturn(false);
        assertEquals(new ParticipantCapture.Examination(List.of(), Optional.of("server_thread_required")),
                adapter.examine(playerId, entityId, true));
    }

    @Test
    void publicationIsOneLiteralSendAfterFreshCapture() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();

        assertTrue(adapter.publish(target, "<red>Hello</red> /op Sam"));

        assertEquals(2, residentReads.get());
        verify(player).sendMessage(chat.resident("Bob", "Sam", "<red>Hello</red> /op Sam", false));
    }

    @Test
    void anOpenConversationNeedsTalkingDistanceItsReplyOnlyHearingAndNeitherTheResidentsSight() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        when(perception.sightLine(any(), any())).thenReturn(ApiResult.success(new SightLine(false, 1.0, 2)));

        assertFalse(adapter.capture(playerId, entityId).succeeded());
        assertEquals(target, adapter.captureOpen(playerId, entityId).value().orElseThrow());
        assertTrue(adapter.publish(target, "Still here."));
        verify(player).sendMessage(chat.resident("Bob", "Sam", "Still here.", false));

        when(physical.position()).thenReturn(position(worldId, 8));
        assertFalse(adapter.captureOpen(playerId, entityId).succeeded());
        assertEquals(target, adapter.captureHeard(playerId, entityId).value().orElseThrow(),
                "a line it heard before work carried it on is still its to answer");
        assertTrue(adapter.publish(target, "Over here."), "a reply already asked for is heard a few blocks on");
        verify(player).sendMessage(chat.resident("Bob", "Sam", "Over here.", false));

        when(physical.position()).thenReturn(position(worldId, 26));
        assertFalse(adapter.captureHeard(playerId, entityId).succeeded());
        assertFalse(adapter.publish(target, "Too far."), "beyond the hearing radius of 24 blocks");
        verify(player, never()).sendMessage(chat.resident("Bob", "Sam", "Too far.", false));
    }

    @Test
    void aResidentWhoseReplacementIsStillCompletingIsNobodyToTalkTo() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        resident.set(ApiResult.success(new VillagerMindContext(actorId.value(), characterId, "Bob", "farmer", "male",
                "village", "DAY", Optional.empty(), ApiOutcome.UNAVAILABLE, "resident_replacing")));

        assertEquals("player_dialogue_resident_unavailable", adapter.capture(playerId, entityId).code());
        assertFalse(adapter.captureOpen(playerId, entityId).succeeded());
        assertFalse(adapter.publish(target, "Hello"), "the dead character's name must not speak");
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void replacementOrRenameAfterGenerationCannotPublish() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        resident.set(ApiResult.success(resident(UUID.randomUUID(), "Bob")));
        assertFalse(adapter.publish(target, "Hello"));
        resident.set(ApiResult.success(resident(characterId, "Mara")));
        assertFalse(adapter.publish(target, "Hello"));
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void departurePermissionLossAndInvalidOutputPreventSend() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        when(player.isOnline()).thenReturn(false);
        assertFalse(adapter.publish(target, "Hello"));
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission("epicai.minds.talk")).thenReturn(false);
        assertFalse(adapter.publish(target, "Hello"));
        when(player.hasPermission("epicai.minds.talk")).thenReturn(true);
        assertFalse(adapter.publish(target, "Hello\nForged speaker"));
        assertFalse(adapter.publish(target, "x".repeat(1_025)));
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void providerExceptionHasOnlyGenericFailure() {
        when(core.actors()).thenThrow(new IllegalStateException("private provider detail"));

        ApiResult<DialogueTarget> result = adapter.capture(playerId, entityId);

        assertEquals("player_dialogue_capture_failed", result.code());
        assertEquals("Player dialogue is unavailable.", result.message());
    }

    @Test
    void presenceSeparatesPresentOutOfRangeAndGoneWithoutSightOrResidentReads() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        int reads = residentReads.get();
        when(perception.sightLine(any(), any())).thenReturn(ApiResult.success(new SightLine(false, 1.0, 2)));
        assertEquals(PlayerDialoguePort.Presence.PRESENT, adapter.presence(target));

        when(physical.position()).thenReturn(position(worldId, 8));
        assertEquals(PlayerDialoguePort.Presence.OUT_OF_RANGE, adapter.presence(target));
        when(physical.position()).thenReturn(position(UUID.randomUUID(), 0));
        assertEquals(PlayerDialoguePort.Presence.OUT_OF_RANGE, adapter.presence(target));
        when(physical.position()).thenReturn(position(worldId, 0));

        when(physical.health()).thenReturn(0.0);
        assertEquals(PlayerDialoguePort.Presence.RESIDENT_GONE, adapter.presence(target));
        when(physical.health()).thenReturn(20.0);
        when(states.physical(actorId)).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "unknown", "No actor"));
        assertEquals(PlayerDialoguePort.Presence.RESIDENT_GONE, adapter.presence(target));
        when(states.physical(actorId)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "busy", "Busy"));
        assertEquals(PlayerDialoguePort.Presence.UNKNOWN, adapter.presence(target));
        when(states.physical(actorId)).thenReturn(ApiResult.success(physical));

        when(server.getEntity(entityId)).thenReturn(null);
        assertEquals(PlayerDialoguePort.Presence.RESIDENT_GONE, adapter.presence(target));
        when(server.getEntity(entityId)).thenReturn(body);
        when(player.hasPermission("epicai.minds.talk")).thenReturn(false);
        assertEquals(PlayerDialoguePort.Presence.PLAYER_BARRED, adapter.presence(target),
                "a player who lost the permission is told apart from one who walked away");
        when(server.getPlayer(playerId)).thenReturn(null);
        assertEquals(PlayerDialoguePort.Presence.PLAYER_GONE, adapter.presence(target));
        assertEquals(reads, residentReads.get());
    }

    @Test
    void aPlayerMayBeRememberedWhileTheyHoldThePermissionOrHaveLeftAndNeverOnAFailedRead() {
        assertTrue(adapter.permitted(playerId));

        when(player.hasPermission("epicai.minds.talk")).thenReturn(false);
        assertFalse(adapter.permitted(playerId), "online without the permission");
        when(player.isOnline()).thenReturn(false);
        assertTrue(adapter.permitted(playerId), "one who has left cannot be asked; their lines were admitted under it");
        when(server.getPlayer(playerId)).thenReturn(null);
        assertTrue(adapter.permitted(playerId));

        when(server.getPlayer(playerId)).thenThrow(new IllegalStateException("private server detail"));
        assertFalse(adapter.permitted(playerId), "a read that fails is not a permission");
        when(server.isPrimaryThread()).thenReturn(false);
        assertFalse(adapter.permitted(playerId));
    }

    @Test
    void presenceAndNoticeStayOnTheServerThread() {
        var sent = new java.util.ArrayList<String>();
        adapter.onNoticeSent((id, words) -> { assertEquals(playerId, id); sent.add(words); });
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        when(server.isPrimaryThread()).thenReturn(false);

        assertEquals(PlayerDialoguePort.Presence.UNKNOWN, adapter.presence(target));
        adapter.notice(playerId, "Late");
        verify(player, never()).sendMessage(any(Component.class));

        when(server.isPrimaryThread()).thenReturn(true);
        adapter.notice(playerId, "Bob has stopped to talk with you.");
        verify(player).sendMessage(chat.notice("Bob has stopped to talk with you."));
        assertEquals(List.of("Bob has stopped to talk with you."), sent);
    }

    @Test
    void aConversationIsHeardByPermittedPlayersNearTheResidentAndNobodyElse() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        Player near = listener(8, true);
        Player barred = listener(3, false);
        Player far = listener(13, true);
        when(server.getOnlinePlayers()).thenAnswer(call -> List.of(player, near, barred, far));

        assertEquals(List.of(near.getUniqueId()), adapter.listeners(target),
                "the speaker, a player without the permission and one beyond 12 blocks are not listeners");

        PaperPlayerDialogue deaf = new PaperPlayerDialogue(plugin, core,
                new PlayerDialogueSettings(true, 4, 2, 6, 24, 32, 300, true, true, 0), id -> resident.get(), chat);
        assertEquals(List.of(), deaf.listeners(target), "a radius of nothing lets nobody overhear");
        when(states.physical(actorId)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "gone", "gone"));
        assertEquals(List.of(), adapter.listeners(target), "a body that cannot be read is heard by nobody");
    }

    @Test
    void onlyParticipantsReceivePlayerEchoAndResidentChatEvenWithLegacyChatConfig() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();
        Player near = listener(8, true);
        Player leaving = listener(8, true);
        Player later = listener(4, true);
        List<UUID> named = List.of(near.getUniqueId(), leaving.getUniqueId());

        adapter.said(target, "Where is the well?", named, java.util.Set.of(playerId));
        verify(player).sendMessage(chat.playerEcho("Sam", "Bob", "Where is the well?", false));
        verify(near, never()).sendMessage(chat.playerEcho("Sam", "Bob", "Where is the well?", true));
        verify(leaving, never()).sendMessage(chat.playerEcho("Sam", "Bob", "Where is the well?", true));

        when(leaving.getLocation()).thenReturn(new Location(world, 30, 64, 0));
        assertTrue(adapter.publish(target, "Past the smithy.", named, java.util.Set.of(playerId)));

        verify(player).sendMessage(chat.resident("Bob", "Sam", "Past the smithy.", false));
        verify(near, never()).sendMessage(any(Component.class));
        verify(leaving, never()).sendMessage(chat.resident("Bob", "Sam", "Past the smithy.", true));
        verify(later, never()).sendMessage(any(Component.class));
    }

    @Test
    void aReplyShowsOverTheResidentsHeadInLinesForThoseWhoHeardItAndARefusalLosesNothing() {
        List<String> shown = new ArrayList<>();
        List<List<UUID>> audiences = new ArrayList<>();
        AtomicBoolean refuse = new AtomicBoolean();
        ResidentSpeechPort speech = new ResidentSpeechPort() {
            @Override
            public boolean say(UUID actor, String text, int ticks, List<UUID> audience) {
                assertEquals(actorId.value(), actor);
                assertEquals(Math.max(60, 30 + text.length()), ticks);
                if (refuse.get()) {
                    throw new IllegalStateException("label unavailable");
                }
                shown.add(text);
                audiences.add(audience);
                return true;
            }

            @Override
            public int maxCharacters() {
                return 28;
            }
        };
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        List<Runnable> booked = new ArrayList<>();
        List<Long> delays = new ArrayList<>();
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTaskLater(any(org.bukkit.plugin.Plugin.class), any(Runnable.class), anyLong()))
                .thenAnswer(call -> {
                    booked.add(call.getArgument(1));
                    delays.add(call.getArgument(2));
                    return mock(BukkitTask.class);
                });
        PaperPlayerDialogue speaking = new PaperPlayerDialogue(plugin, core,
                new PlayerDialogueSettings(true, 4, 2, 6), id -> resident.get(), () -> Optional.of(speech), chat);
        DialogueTarget target = speaking.capture(playerId, entityId).value().orElseThrow();
        Player near = listener(8, true);

        assertTrue(speaking.publish(target, "The gate sticks again and nobody mends it.", List.of(near.getUniqueId()), java.util.Set.of(playerId)));

        assertEquals(List.of("The gate sticks again and"), shown, "the first line, cut at a word");
        assertEquals(List.of(60L), delays, "the next line is booked for the tick this one ends");
        verify(near, never()).sendMessage(any(Component.class));

        when(near.getLocation()).thenReturn(new Location(world, 30, 64, 0));
        booked.removeFirst().run();
        assertEquals(List.of("The gate sticks again and", "nobody mends it."), shown);
        assertEquals(List.of(List.of(playerId, near.getUniqueId()), List.of(playerId)), audiences,
                "a listener who walked off is not shown the second line");
        assertTrue(booked.isEmpty(), "the last line books nothing");

        speaking.publish(target, "One two three four five six seven eight nine ten.", List.of(), java.util.Set.of(playerId));
        Runnable restOfOlderReply = booked.removeFirst();
        speaking.publish(target, "Morning.", List.of(), java.util.Set.of(playerId));
        int before = shown.size();
        restOfOlderReply.run();
        assertEquals(before, shown.size(), "a newer reply ends an older one's lines");

        refuse.set(true);
        assertTrue(speaking.publish(target, "Evening.", List.of(), java.util.Set.of(playerId)), "the reply still reached chat");
        verify(player).sendMessage(chat.resident("Bob", "Sam", "Evening.", false));
    }

    @Test
    void closeStopsCapturesNoticesAndLines() {
        DialogueTarget target = adapter.capture(playerId, entityId).value().orElseThrow();

        adapter.close();
        adapter.close();

        assertFalse(adapter.capture(playerId, entityId).succeeded());
        assertFalse(adapter.publish(target, "Too late."));
        adapter.said(target, "Hello?", List.of(), java.util.Set.of(playerId));
        adapter.notice(playerId, "Late");
        assertEquals(List.of(), adapter.listeners(target));
        verify(player, never()).sendMessage(any(Component.class));
    }

    /** Another online player standing that many blocks from the resident, in its world. */
    private Player listener(double blocksAway, boolean permitted) {
        Player other = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(other.getUniqueId()).thenReturn(id);
        when(other.isOnline()).thenReturn(true);
        when(other.hasPermission("epicai.minds.talk")).thenReturn(permitted);
        when(other.getWorld()).thenReturn(world);
        when(other.getLocation()).thenReturn(new Location(world, blocksAway, 64, 0));
        when(server.getPlayer(id)).thenReturn(other);
        return other;
    }

    private VillagerMindContext resident(UUID identity, String name) {
        return new VillagerMindContext(actorId.value(), identity, name, "farmer", "male", "village", "DAY",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "resident_not_observed");
    }

    private WorldPosition position(UUID id, double x) {
        return new WorldPosition(id, "minecraft:overworld", x, 64, 0, 0, 0);
    }
}
