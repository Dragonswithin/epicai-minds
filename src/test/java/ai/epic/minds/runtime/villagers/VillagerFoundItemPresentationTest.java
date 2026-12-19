package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.villagers.api.*;
import java.util.UUID;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicesManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Exercises the owner's private held offer and confirmed release through the Villagers presenter. */
final class VillagerFoundItemPresentationTest {
    private Predicate<VillagerFoundItem> present;

    @Test void onlyTheOriginalOnlineDropperGetsTheReturnButtonThenOneStyledConfirmationAfterRelease() throws Exception {
        var plugin = mock(JavaPlugin.class);
        var server = mock(Server.class);
        var services = mock(ServicesManager.class);
        var plugins = mock(PluginManager.class);
        var api = mock(EpicAiVillagersApi.class);
        var property = mock(VillagerFoundPropertyService.class);
        var registration = mock(AutoCloseable.class);
        var player = mock(Player.class);
        var playerId = UUID.randomUUID();
        var item = new VillagerFoundItem(UUID.randomUUID(), playerId, new ActorId(UUID.randomUUID()),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "Agnes",
                new ItemKey("minecraft:diamond_pickaxe"), 1, VillagerFoundItem.State.HELD);
        var pending = withState(item, VillagerFoundItem.State.PENDING_RETURN);
        var returned = withState(item, VillagerFoundItem.State.RETURNED);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getServicesManager()).thenReturn(services);
        when(server.getPluginManager()).thenReturn(plugins);
        when(plugins.isPluginEnabled("EpicAI-Villagers")).thenReturn(true);
        when(services.load(EpicAiVillagersApi.class)).thenReturn(api);
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 6));
        when(api.foundProperty()).thenReturn(property);
        when(property.register(eq(VillagerConversationHolds.HOLDER), any())).thenAnswer(call -> {
            present = call.getArgument(1);
            return ApiResult.success(registration);
        });
        var owner = VillagerFoundItemPresentation.install(plugin, MindsChatPresentation.defaults()).orElseThrow();
        assertFalse(present.test(item), "An absent owner leaves the find in Villagers custody");
        assertFalse(present.test(returned));
        when(server.getPlayer(playerId)).thenReturn(player);
        when(player.isOnline()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        assertFalse(present.test(item));
        assertFalse(present.test(returned));
        when(player.getUniqueId()).thenReturn(playerId);
        assertTrue(present.test(item));
        assertFalse(present.test(pending), "A pending handback cannot announce a release.");
        assertTrue(present.test(returned));
        var line = ArgumentCaptor.forClass(Component.class);
        verify(player, times(2)).sendMessage(line.capture());
        var prompt = line.getAllValues().getFirst();
        assertEquals("* Agnes: Hey, you dropped your diamond pickaxe. Would you like it back? [Return]",
                PlainTextComponentSerializer.plainText().serialize(prompt));
        assertEquals(NamedTextColor.AQUA, prompt.color());
        assertEquals(ClickEvent.runCommand("/epicaivillagers return " + item.claim()), prompt.children().getLast().clickEvent());
        var confirmation = line.getAllValues().getLast();
        assertEquals("* Agnes: I put it down for you.", PlainTextComponentSerializer.plainText().serialize(confirmation));
        assertEquals(NamedTextColor.AQUA, confirmation.color());
        assertEquals(MindsChatPresentation.defaults().warning("Agnes", "I put it down for you."), confirmation,
                "The confirmation has the ordinary private marker and contains no button or click event.");
        verify(player, never()).hasPermission(anyString());
        verify(property, never()).returnToPlayer(any(), any(), any());
        verify(server, never()).getOnlinePlayers();
        owner.close();
        assertFalse(present.test(item));
        assertFalse(present.test(returned));
        verify(registration).close();
    }

    private static VillagerFoundItem withState(VillagerFoundItem item, VillagerFoundItem.State state) {
        return new VillagerFoundItem(item.claim(), item.player(), item.actor(), item.character(), item.body(),
                item.world(), item.residentName(), item.item(), item.amount(), state);
    }
}
