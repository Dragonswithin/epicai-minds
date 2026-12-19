package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.minds.runtime.chat.MindsChatPresentation;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Sends both Paper command forms to the real dialogue service in an offline world. Explicit
 * opening, any prior invitation and chat focus stay with the real session. Only the nearby
 * entities and infrastructure used by the declaring command are mocked. The chat routing test
 * delivers real Paper chat events through the installed listener and dispatches private input to
 * the same server-thread session. Generated words come from the in-memory fixture.
 */
final class NamedResidentReplyTest extends PlayerDialogueTestFixture {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final Server server = mock(Server.class);
    private final Player visitor = mock(Player.class);
    private final World world = mock(World.class);
    private final PluginCommand mindsCommand = mock(PluginCommand.class);
    private final PluginCommand replyCommand = mock(PluginCommand.class);
    private final YamlConfiguration config = new YamlConfiguration();
    private final double reach = 6;
    private MindsOperatorCommand commands;

    @BeforeEach
    void commandsAndVisitor() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(config);
        when(server.isPrimaryThread()).thenReturn(true);
        when(plugin.getCommand("minds")).thenReturn(mindsCommand);
        when(plugin.getCommand("reply")).thenReturn(replyCommand);
        when(visitor.getWorld()).thenReturn(world);
        when(visitor.getLocation()).thenReturn(new Location(world, 0, 60, 0));
        when(visitor.getUniqueId()).thenReturn(player);
        when(visitor.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(true);
        commands = new MindsOperatorCommand(plugin, unused -> java.util.Optional.empty(),
                unused -> { throw new AssertionError("Named replies use actual dialogue capture."); },
                unused -> List.of(), reach);
    }

    @Test
    void uniqueNamedBodyOpensPrivateFocusWithoutAimOrModelAndBothFormsShareIt() {
        commands.install(port, service);
        var target = body(entity, world, reach, 0);
        when(visitor.getNearbyEntities(reach, reach, reach)).thenReturn(List.of(target));
        port.residentCanSeePlayer = false;
        assertTrue(service.chatFocus(player).isEmpty(), "ordinary chat still has no private destination");
        commands.onCommand(visitor, replyCommand, "reply", new String[]{"bOb"});
        var opened = service.chatFocus(player).orElseThrow();
        assertEquals(entity, opened.target.entityId());
        commands.onCommand(visitor, mindsCommand, "minds", new String[]{"reply", "Bob"});
        assertEquals(opened, service.chatFocus(player).orElseThrow());
        assertEquals(1, port.starts.size());
        assertTrue(requests.isEmpty());
        verify(visitor, never()).getTargetEntity(anyInt(), anyBoolean());
    }

    @Test
    void twoEligibleResidentsWithTheSameNameLeaveChatPublicAndExplainAmbiguity() {
        commands.install(port, service);
        var first = body(entity, world, 1, 0);
        var second = body(addResident(player), world, 2, 0);
        when(visitor.getNearbyEntities(reach, reach, reach)).thenReturn(List.of(first, second));
        commands.onCommand(visitor, mindsCommand, "minds", new String[]{"reply", "Bob"});
        assertTrue(service.chatFocus(player).isEmpty());
        assertTrue(port.starts.isEmpty());
        verify(visitor).sendMessage(MindsChatPresentation.from(config).notice(
                "More than one nearby resident has that name. Move closer to just one and try again."));
    }

    @Test
    void otherWorldAndCubeCornerCannotOpenAndMissingPermissionCannotReadAnyBody() {
        commands.install(port, service);
        var far = body(entity, world, 5, 5);
        var elsewhere = body(addResident(player), mock(World.class), 1, 0);
        when(visitor.getNearbyEntities(reach, reach, reach)).thenReturn(List.of(far, elsewhere));
        commands.onCommand(visitor, replyCommand, "reply", new String[]{"Bob"});
        assertTrue(service.chatFocus(player).isEmpty());
        assertEquals(0, port.captures);
        when(visitor.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(false);
        commands.onCommand(visitor, mindsCommand, "minds", new String[]{"reply", "Bob"});
        verify(visitor, org.mockito.Mockito.times(1)).getNearbyEntities(reach, reach, reach);
        assertTrue(port.starts.isEmpty());
        assertTrue(requests.isEmpty());
    }

    @Test
    void acceptingAnExistingGreetingByNameKeepsItsSessionAndDoesNotRequestAnotherTurn() {
        enableProactiveHold();
        commands.install(port, service);
        var target = body(entity, world, 2, 0);
        when(visitor.getNearbyEntities(reach, reach, reach)).thenReturn(List.of(target));
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, "[A visitor came up.]"));
        drain();
        complete(0, "Hello, traveller.");
        assertTrue(service.chatFocus(player).isEmpty());
        commands.onCommand(visitor, mindsCommand, "minds", new String[]{"reply", "Bob"});
        assertEquals(entity, service.chatFocus(player).orElseThrow().target.entityId());
        assertEquals(1, requests.size());
        assertEquals(1, port.starts.size());
    }

    @Test
    void publicChatSurvivesAnAddressedInvitationUntilNamedReplyRoutesOnlyTheSpeakersPrivateTurn() {
        enableProactiveHold();
        commands.install(port, service);
        Mannequin resident = body(entity, world, 2, 0);
        when(visitor.getNearbyEntities(reach, reach, reach)).thenReturn(List.of(resident));
        when(visitor.isOnline()).thenReturn(true);
        when(server.getPlayer(player)).thenReturn(visitor);
        Player witness = mock(Player.class);
        UUID witnessId = UUID.randomUUID();
        when(witness.getUniqueId()).thenReturn(witnessId);
        when(witness.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(true);

        var core = mock(EpicAiCoreApi.class);
        var events = mock(EventService.class);
        when(core.events()).thenReturn(events);
        when(events.subscribe(any(), any(), any())).thenReturn(ApiResult.success(mock(EventSubscription.class)));
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        var scheduler = mock(BukkitScheduler.class);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.isPrimaryThread()).thenAnswer(call -> mainThread.get());
        when(scheduler.callSyncMethod(any(), any())).thenAnswer(call -> {
            Callable<?> task = call.getArgument(1);
            mainThread.set(true);
            try {
                return CompletableFuture.completedFuture(task.call());
            } finally {
                mainThread.set(false);
            }
        });

        var gestures = new PaperTalkGestures(plugin, core, new PlayerDialogueSettings(true, 8, 4, reach),
                ignored -> ApiResult.success(residents.get(actor)));
        gestures.install(service);
        String greeting = "Hello, traveller.";
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, "[A visitor came up.]"));
        drain();
        complete(0, greeting);
        assertEquals(List.of(greeting), port.privateReplies);
        assertTrue(port.starts.isEmpty());
        assertTrue(service.chatFocus(player).isEmpty());

        Set<Audience> audience = Set.of(visitor, witness);
        var publicLine = chat(visitor, audience, "Does anyone know where the road goes?");
        mainThread.set(false);
        gestures.onChat(publicLine);
        mainThread.set(true);
        assertFalse(publicLine.isCancelled());
        assertEquals(audience, publicLine.viewers());
        assertEquals(1, requests.size(), "The greeting is the only request so far.");
        assertTrue(service.chatFocus(player).isEmpty());

        commands.onCommand(visitor, replyCommand, "reply", new String[]{"Bob"});
        commands.onCommand(visitor, replyCommand, "reply", new String[]{"Bob"});
        DialogueSession opened = service.chatFocus(player).orElseThrow();
        assertEquals(port.targets.get(entity), opened.target);
        assertEquals(List.of(opened.target), port.starts);
        assertEquals(List.of(greeting), port.privateReplies);
        assertEquals(1, requests.size(), "Opening or repeating the command does not generate a reply.");

        String answer = "I came across the old bridge.";
        var privateLine = chat(visitor, audience, answer);
        var bystanderLine = chat(witness, audience, "I can see the river.");
        mainThread.set(false);
        gestures.onChat(privateLine);
        gestures.onChat(bystanderLine);
        mainThread.set(true);
        drain();
        assertTrue(privateLine.isCancelled());
        assertFalse(bystanderLine.isCancelled());
        assertEquals(audience, bystanderLine.viewers());
        assertTrue(service.chatFocus(witnessId).isEmpty());
        assertEquals(2, requests.size());
        assertEquals(actor, requests.get(1).actorId());
        assertEquals(answer, requests.get(1).input());
        complete(1, "I know that bridge.");
        assertEquals(List.of(greeting, "I know that bridge."), port.privateReplies);
        assertEquals(opened, service.chatFocus(player).orElseThrow());
    }

    private AsyncChatEvent chat(Player sender, Set<Audience> viewers, String words) {
        Component message = Component.text(words);
        return new AsyncChatEvent(true, sender, new HashSet<>(viewers), mock(ChatRenderer.class),
                message, message, mock(SignedMessage.class));
    }

    private Mannequin body(UUID id, World where, double x, double z) {
        Mannequin body = mock(Mannequin.class);
        when(body.getUniqueId()).thenReturn(id);
        when(body.getWorld()).thenReturn(where);
        when(body.getLocation()).thenReturn(new Location(where, x, 60, z));
        when(visitor.canSee(body)).thenReturn(true);
        return body;
    }
}
