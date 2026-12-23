package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.CoreEventListener;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that what a player does in the world becomes a conversation, against mocked Paper
 * and Core types and a mocked {@link PlayerDialogueService}.
 *
 * <p>A right-click opens explicit dialogue. The listener revalidates that same player's session
 * when routing a chat event. Aiming, unsolicited greetings, other players' sessions and paid
 * offers cannot opt a player in. No server, model or scheduler worker runs.
 */
final class PaperTalkGesturesTest {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final Server server = mock(Server.class);
    private final PluginManager plugins = mock(PluginManager.class);
    private final BukkitScheduler scheduler = mock(BukkitScheduler.class);
    private final EpicAiCoreApi core = mock(EpicAiCoreApi.class);
    private final EventService events = mock(EventService.class);
    private final ActorService actors = mock(ActorService.class);
    private final ActorSnapshot snapshot = mock(ActorSnapshot.class);
    private final EventSubscription subscription = mock(EventSubscription.class);
    private final PlayerDialogueService controller = mock(PlayerDialogueService.class);
    private final Player player = mock(Player.class);
    private final Mannequin body = mock(Mannequin.class);
    private final UUID playerId = UUID.randomUUID();
    private final UUID entityId = UUID.randomUUID();
    private final ActorId actorId = ActorId.random();
    private final DialogueSession clicked = new DialogueSession(new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(),
            entityId, playerId, "Visitor", "Resident"), new Gathering(UUID.randomUUID(), null, null));
    private final ResidentActionPort giftOwner = mock(ResidentActionPort.class);
    private final UUID characterId = UUID.randomUUID();
    private final Set<UUID> residents = new HashSet<>();
    private final AtomicReference<CoreEventListener> clicks = new AtomicReference<>();
    private PaperTalkGestures gestures;

    @BeforeEach
    void installedGestures() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(new org.bukkit.configuration.file.YamlConfiguration());
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("PaperTalkGesturesTest"));
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPlayer(playerId)).thenReturn(player);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission("epicai.minds.talk")).thenReturn(true);
        when(body.getUniqueId()).thenReturn(entityId);
        when(server.getEntity(entityId)).thenReturn(body);
        when(body.isValid()).thenReturn(true);
        when(player.canSee(body)).thenReturn(true);
        when(player.hasLineOfSight(body)).thenReturn(true);
        when(core.events()).thenReturn(events);
        when(core.actors()).thenReturn(actors);
        when(actors.snapshot(actorId)).thenReturn(ApiResult.success(snapshot));
        when(snapshot.providerKey()).thenReturn(ActorProviderKey.paperMannequin(entityId));
        when(events.subscribe(any(), any(), any())).thenAnswer(call -> {
            assertEquals(Set.of(CoreEventKind.INTERACTION), call.getArgument(1));
            clicks.set(call.getArgument(2));
            return ApiResult.success(subscription);
        });
        when(controller.chatFocus(playerId)).thenReturn(Optional.empty());
        when(controller.say(any(), any(), any())).thenReturn(new CompletableFuture<>());
        // As the service does it: only the session that is still the player's chat focus takes the line.
        when(controller.sayFromChat(any(), any())).thenAnswer(call -> controller.chatFocus(playerId)
                .filter(focus -> focus == call.getArgument(0))
                .map(focus -> controller.say(playerId, focus.target.entityId(), call.getArgument(1))));
        residents.add(entityId);
        gestures = new PaperTalkGestures(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6),
                id -> residents.contains(id) ? ApiResult.success(resident())
                        : ApiResult.failure(ApiOutcome.NOT_FOUND, "not_resident", "none"), () -> Optional.of(giftOwner));
        gestures.install(controller);
    }

    @Test
    void aRealSneakUseOpensOnlyTheGiversWindowWithoutTalkAndARefusalDoesNotFallThrough() {
        when(player.isSneaking()).thenReturn(true);
        when(giftOwner.openGift(actorId.value(), characterId, playerId)).thenReturn(CompletableFuture.completedFuture(Optional.of(UUID.randomUUID())));
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(giftOwner).openGift(actorId.value(), characterId, playerId);
        verifyNoInteractions(controller);
        when(giftOwner.openGift(actorId.value(), characterId, playerId)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(giftOwner, times(2)).openGift(actorId.value(), characterId, playerId);
        verifyNoInteractions(controller);
        when(player.isSneaking()).thenReturn(false);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(controller).open(playerId, entityId);
        verifyNoMoreInteractions(giftOwner);
    }

    @Test
    void aVisiblePhysicalGiftDoesNotRequireOrGrantDialoguePermission() {
        when(player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(false);
        when(player.isSneaking()).thenReturn(true);
        when(giftOwner.openGift(actorId.value(), characterId, playerId))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(UUID.randomUUID())));
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(giftOwner).openGift(actorId.value(), characterId, playerId);

        when(player.isSneaking()).thenReturn(false);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        when(player.isSneaking()).thenReturn(true);
        when(player.canSee(body)).thenReturn(false);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        when(player.canSee(body)).thenReturn(true);
        when(player.hasLineOfSight(body)).thenReturn(false);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verifyNoMoreInteractions(giftOwner);
        verifyNoInteractions(controller);
    }

    @Test
    void aLateGiftRefusalCannotNotifyANewConnectionOrTurnTheGestureIntoTalk() {
        when(player.isSneaking()).thenReturn(true);
        var pending = new CompletableFuture<Optional<UUID>>();
        when(giftOwner.openGift(actorId.value(), characterId, playerId)).thenReturn(pending);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(player, never()).sendMessage(any(Component.class));

        when(server.isPrimaryThread()).thenReturn(false);
        AtomicReference<Runnable> posted = new AtomicReference<>();
        when(scheduler.runTask(any(org.bukkit.plugin.Plugin.class), any(Runnable.class))).thenAnswer(call -> {
            posted.set(call.getArgument(1));
            return mock(BukkitTask.class);
        });
        pending.completeExceptionally(new TimeoutException("opening result lost"));
        verify(player, never()).sendMessage(any(Component.class));
        Player rejoined = mock(Player.class);
        when(server.getPlayer(playerId)).thenReturn(rejoined);
        posted.get().run();

        verify(player, never()).sendMessage(any(Component.class));
        verify(rejoined, never()).sendMessage(any(Component.class));
        verify(giftOwner).openGift(actorId.value(), characterId, playerId);
        verifyNoInteractions(controller);
    }

    @Test
    void aLineInAnOpenConversationIsSaidToThatResidentAndTakenOutOfChat() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent event = chat("And then?");

        gestures.onChat(event);

        verify(controller).say(playerId, entityId, "And then?");
        verify(event).setCancelled(true);
    }

    @Test
    @SuppressWarnings("deprecation")
    void aLineForAResidentIsCancelledOnTheLegacyEventAndStillReachesThatResident() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        org.bukkit.event.player.AsyncPlayerChatEvent legacy = legacyChat("And then?");
        gestures.onLegacyChat(legacy);
        verify(legacy).setCancelled(true);
        verify(legacy, never()).getMessage();

        // Paper copies the legacy cancellation onto the modern event.
        AsyncChatEvent modern = chat("And then?");
        when(modern.isCancelled()).thenReturn(true);
        gestures.onChat(modern);

        verify(controller).say(playerId, entityId, "And then?");
        verify(modern).setCancelled(true);
    }

    @Test
    @SuppressWarnings("deprecation")
    void aPublicLineIsLeftAloneOnTheLegacyEvent() {
        org.bukkit.event.player.AsyncPlayerChatEvent legacy = legacyChat("Good morning.");
        gestures.onLegacyChat(legacy);
        verify(legacy, never()).setCancelled(true);
        verify(legacy, never()).getMessage();
    }

    @Test
    void aLineAnotherPluginWithheldIsNeverTakenForAResident() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent muted = chat("Let me speak.");
        when(muted.isCancelled()).thenReturn(true);

        gestures.onChat(muted);

        verify(controller, never()).say(any(), any(), any());
        verify(muted, never()).message();
    }

    @Test
    @SuppressWarnings("deprecation")
    void aClaimedLineStaysOutOfPublicChatWhenTheConversationEndsInBetween() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        gestures.onLegacyChat(legacyChat("Bye then."));
        when(controller.chatFocus(playerId)).thenReturn(Optional.empty());
        AsyncChatEvent modern = chat("Bye then.");
        when(modern.isCancelled()).thenReturn(true);

        gestures.onChat(modern);

        verify(modern).setCancelled(true);
        verify(controller, never()).say(any(), any(), any());
    }

    @Test
    void lookingAtAResidentNeverSelectsOrSwitchesTheChatPartner() {
        when(player.getTargetEntity(6, false)).thenReturn(body);
        AsyncChatEvent publicLine = chat("Good morning.");
        gestures.onChat(publicLine);
        verify(publicLine, never()).message();
        verify(publicLine, never()).setCancelled(true);
        verify(controller, never()).say(any(), any(), any());
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent explicitLine = chat("And then?");
        gestures.onChat(explicitLine);
        verify(controller).say(playerId, clicked.target.entityId(), "And then?");
        verify(player, never()).getTargetEntity(6, false);
    }

    @Test
    void aPublicLineAfterAResidentSpokeFirstStaysOrdinaryChatAndReachesNoModel() {
        when(controller.inConversation(playerId)).thenReturn(true); // A first word waits for an answer.
        when(controller.chatFocus(playerId)).thenReturn(Optional.empty()); // Which takes no line not aimed at it.
        when(player.getTargetEntity(6, false)).thenReturn(body);
        when(server.isPrimaryThread()).thenReturn(false);
        AsyncChatEvent event = chat("Anyone up for a trip to the mine?");

        gestures.onChat(event);

        verify(controller, never()).say(any(), any(), any());
        verify(event, never()).setCancelled(true);
        verify(event, never()).message();
        verifyNoInteractions(scheduler);
    }

    @Test
    void anotherPlayerWatchingTheSameResidentKeepsPublicChat() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        Player bystander = mock(Player.class);
        UUID other = UUID.randomUUID();
        when(bystander.getUniqueId()).thenReturn(other);
        when(bystander.hasPermission("epicai.minds.talk")).thenReturn(true);
        when(bystander.getTargetEntity(6, false)).thenReturn(body);
        AsyncChatEvent publicChat = mock(AsyncChatEvent.class);
        when(publicChat.getPlayer()).thenReturn(bystander);

        gestures.onChat(publicChat);
        gestures.onChat(chat("Private reply"));

        verify(publicChat, never()).message();
        verify(publicChat, never()).setCancelled(anyBoolean());
        verify(controller, never()).say(org.mockito.ArgumentMatchers.eq(other), any(), any());
        verify(controller).say(playerId, entityId, "Private reply");
    }

    @Test
    void aClosedAndReopenedSessionCannotTakeAnEarlierAsyncMessage() {
        DialogueSession reopened = new DialogueSession(clicked.target, clicked.gathering);
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked)).thenReturn(Optional.of(reopened));
        AsyncChatEvent delayed = chat("For the first conversation only.");

        gestures.onChat(delayed);

        verify(controller, never()).say(any(), any(), any());
        verify(delayed).setCancelled(true);
    }

    @Test
    void aLineMeantForNobodyStaysOrdinaryChat() {
        AsyncChatEvent plain = chat("Anyone seen my horse?");
        gestures.onChat(plain);

        residents.clear(); // A mannequin under the crosshair that Villagers does not know is not a resident.
        when(player.getTargetEntity(6, false)).thenReturn(body);
        AsyncChatEvent atAnotherPluginsActor = chat("Hello there.");
        gestures.onChat(atAnotherPluginsActor);

        verify(controller, never()).say(any(), any(), any());
        verify(plain, never()).setCancelled(anyBoolean());
        verify(atAnotherPluginsActor, never()).setCancelled(anyBoolean());
    }

    @Test
    void aPlayerWithoutThePermissionIsLeftAloneInChatAndWhenTheyClick() {
        when(player.hasPermission("epicai.minds.talk")).thenReturn(false);
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent event = chat("Hello.");

        gestures.onChat(event);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));

        verifyNoInteractions(controller);
        verify(event, never()).setCancelled(anyBoolean());
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void aPrivateLineStaysOutOfPublicChatEvenWhenItsServerDispatchTimesOut() throws Exception {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AtomicReference<Callable<Boolean>> asked = new AtomicReference<>();
        when(scheduler.callSyncMethod(any(), any())).thenAnswer(call -> {
            asked.set(call.getArgument(1));
            when(server.isPrimaryThread()).thenReturn(true);
            asked.get().call(); // The scheduler runs it on the server thread.
            when(server.isPrimaryThread()).thenReturn(false);
            return CompletableFuture.completedFuture(null);
        });
        when(server.isPrimaryThread()).thenReturn(false);
        AsyncChatEvent answered = chat("Hello.");

        gestures.onChat(answered);

        verify(controller).say(playerId, entityId, "Hello.");
        verify(answered).setCancelled(true);

        @SuppressWarnings("unchecked")
        Future<Boolean> silent = mock(Future.class);
        when(silent.get(anyLong(), any())).thenThrow(new TimeoutException());
        doAnswer(call -> {
            asked.set(call.getArgument(1));
            return silent;
        }).when(scheduler).callSyncMethod(any(), any());
        AsyncChatEvent unanswered = chat("Still there?");

        gestures.onChat(unanswered);

        verify(unanswered).setCancelled(true);
        verify(silent).cancel(false);
        when(server.isPrimaryThread()).thenReturn(true);
        asked.get().call(); // A scheduler that still invokes the timed-out task must leave it unclaimed.
        verify(controller, times(1)).say(any(), any(), any());
    }

    @Test
    void schedulerRejectionCannotReleasePrivateTextIntoPublicChat() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        when(server.isPrimaryThread()).thenReturn(false);
        when(scheduler.callSyncMethod(any(), any())).thenThrow(new IllegalStateException("stopped"));
        AsyncChatEvent privateLine = chat("Just for this resident.");

        gestures.onChat(privateLine);

        verify(privateLine).setCancelled(true);
        verify(controller, never()).say(any(), any(), any());
    }

    @Test
    void aRightClickOpensAConversationAndARefusalStaysSilent() {
        when(controller.open(playerId, entityId)).thenReturn(PlayerDialogueService.OPENED, "dialogue_actor_in_use");

        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(controller).open(playerId, entityId);
        verify(player, never()).sendMessage(any(Component.class));

        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(player, never()).sendMessage(any(Component.class));
        verify(controller, never()).say(any(), any(), any());
    }

    @Test
    void rightClickOnlyOpensTalkAndDoesNotActAsFinancialConsent() {
        when(controller.open(playerId, entityId)).thenReturn(PlayerDialogueService.OPENED);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(controller).open(playerId, entityId);
        verifyNoMoreInteractions(controller);
    }

    @Test
    void anAttackAndAClickOnABodyVillagersDoesNotKnowAreNotForThisPlugin() {
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.ATTACK));
        residents.clear();
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));

        verify(controller, never()).open(any(), any());
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void aCappedPrivateTurnIsSilent() {
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        when(controller.say(playerId, entityId, "Hello")).thenReturn(CompletableFuture.completedFuture(
                new DialogueTurnResult(DialogueTurnResult.Status.UNAVAILABLE, "spend_player_day", Optional.empty())));

        gestures.onChat(chat("Hello"));

        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void aLateProviderFailureIsLoggedWithoutAPlayerMessage() {
        CompletableFuture<DialogueTurnResult> pending = new CompletableFuture<>();
        AtomicReference<Runnable> posted = new AtomicReference<>();
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        when(controller.say(playerId, entityId, "Hello")).thenReturn(pending);
        when(scheduler.runTask(any(org.bukkit.plugin.Plugin.class), any(Runnable.class))).thenAnswer(call -> {
            posted.set(call.getArgument(1));
            return mock(BukkitTask.class);
        });
        gestures.onChat(chat("Hello"));
        when(server.isPrimaryThread()).thenReturn(false);

        pending.completeExceptionally(new IllegalStateException("private failure and prompt"));

        verify(player, never()).sendMessage(any(Component.class));
        when(server.isPrimaryThread()).thenReturn(true);
        posted.get().run();
        verify(player, never()).sendMessage(any(Component.class));
    }

    @Test
    void quittingEndsTheConversationAndCloseStopsListening() {
        PlayerQuitEvent quit = mock(PlayerQuitEvent.class);
        when(quit.getPlayer()).thenReturn(player);
        gestures.onQuit(quit);
        verify(controller).end(playerId);

        gestures.close();
        gestures.close();

        verify(subscription).close();
        verify(controller, never()).close();
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent late = chat("Hello?");
        gestures.onChat(late);
        clicks.get().onCoreEvent(used(CoreEventDetail.InteractionAction.USE));
        verify(late, never()).setCancelled(anyBoolean());
        verify(controller, never()).say(any(), any(), any());
        verify(controller, never()).open(any(), any());
    }

    @Test
    void chatStillWorksWhenCoreRefusesTheClickSubscription() {
        EventService refusing = mock(EventService.class);
        when(core.events()).thenReturn(refusing);
        when(refusing.subscribe(any(), any(), any()))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "subscriptions_full", "full"));
        PaperTalkGestures second = new PaperTalkGestures(plugin, core, new PlayerDialogueSettings(true, 4, 2, 6),
                id -> ApiResult.success(resident()));
        second.install(controller);
        when(controller.chatFocus(playerId)).thenReturn(Optional.of(clicked));
        AsyncChatEvent event = chat("Hello.");

        second.onChat(event);

        verify(event).setCancelled(true);
        second.close();
        assertTrue(true, "closing with no subscription to close is not an error");
    }

    @SuppressWarnings("deprecation")
    private org.bukkit.event.player.AsyncPlayerChatEvent legacyChat(String text) {
        org.bukkit.event.player.AsyncPlayerChatEvent event = mock(org.bukkit.event.player.AsyncPlayerChatEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.getMessage()).thenReturn(text);
        return event;
    }

    private AsyncChatEvent chat(String text) {
        AsyncChatEvent event = mock(AsyncChatEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.message()).thenReturn(Component.text(text));
        return event;
    }

    private CoreEvent used(CoreEventDetail.InteractionAction action) {
        return new CoreEvent(7, CoreEventKind.INTERACTION, Optional.of(actorId), Optional.of(playerId.toString()),
                action == CoreEventDetail.InteractionAction.USE ? "player_used" : "player_attacked", 123,
                Instant.EPOCH, Optional.of(new CoreEventDetail.PlayerInteraction(playerId, action)), UUID.randomUUID());
    }

    private VillagerMindContext resident() {
        return new VillagerMindContext(actorId.value(), characterId, "Bob", "farmer", "male", "village", "DAY",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "resident_not_observed");
    }
    private static Component formatted(String source) {
        String prefix = "[EpicAI-Minds] ";
        return ai.epic.minds.runtime.chat.MindsChatPresentation.defaults().notice(
                source.startsWith(prefix) ? source.substring(prefix.length()) : source);
    }

}
