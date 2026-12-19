package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.villagers.api.*;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercises the actual gift-open adapter and the original the test server Elsa window receipt against a controlled Paper connection. */
class VillagerWindowGiftThanksTest {
    final UUID session = UUID.fromString("38a25140-e670-4aa9-9111-7ef935d01c44");
    final UUID operation = UUID.fromString("49bbd955-b0ee-4074-bf13-9a96a6182f3d");
    final UUID donor = UUID.fromString("a9616089-eeb2-366a-8b4d-3547b02213b5");
    final UUID body = UUID.fromString("03f1b7bc-2c31-43ab-b669-c6203093a67b");
    final UUID character = UUID.fromString("31f65c83-8708-3eee-9800-467d4b95d2b8");
    final UUID world = UUID.fromString("125c0246-455c-493f-afa1-26d2a47908d5");
    final ActorId actor = new ActorId(UUID.fromString("4735c93d-dc98-3e69-b47c-1c42548ad2ed"));
    final UUID journal = UUID.fromString("19a53679-e9e2-4367-9368-38454f521f3f");
    final Instant time = Instant.parse("2026-11-18T16:47:43.502115710Z");
    final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    final VillagerEventService events = mock(VillagerEventService.class);
    final Server server = mock(Server.class);
    final Player player = mock(Player.class);
    final Player stranger = mock(Player.class);
    final BukkitTask task = mock(BukkitTask.class);
    final Clock clock = mock(Clock.class);
    Instant now = time.minusSeconds(1);
    VillagerWindowGiftThanks thanks;
    VillagerResidentActions actions;

    @BeforeEach void start() {
        var plugin = mock(JavaPlugin.class);
        var scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(scheduler.runTaskTimer(eq(plugin),any(Runnable.class),eq(1L),eq(10L))).thenReturn(task);
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getPlayer(donor)).thenReturn(player);
        when(player.isOnline()).thenReturn(true);
        when(player.getName()).thenReturn("VillageGiftTest");
        when(player.getUniqueId()).thenReturn(donor);
        var place = mock(World.class);
        when(place.getUID()).thenReturn(world);
        when(player.getWorld()).thenReturn(place);
        var mannequin = mock(Mannequin.class);
        when(server.getEntity(body)).thenReturn(mannequin);
        when(mannequin.isValid()).thenReturn(true);
        when(mannequin.getWorld()).thenReturn(place);
        var residents = mock(VillagerResidentService.class);
        when(api.residents()).thenReturn(residents);
        var elsa = mock(VillagerResidentProfile.class);
        when(elsa.actorId()).thenReturn(actor);
        when(elsa.identityId()).thenReturn(character);
        when(elsa.identityName()).thenReturn("Elsa");
        when(residents.byEntity(body)).thenReturn(Optional.of(elsa));
        when(api.events()).thenReturn(events);
        var calls = mock(VillagerRequestService.class);
        when(api.requests()).thenReturn(calls);
        when(calls.openGift(VillagerConversationHolds.HOLDER,actor,character,donor))
                .thenReturn(CompletableFuture.completedFuture(ApiResult.success(session)));
        when(events.replayGifts(VillagerConversationHolds.HOLDER,Optional.empty(),1)).thenReturn(ApiResult.success(page(1)));
        when(clock.instant()).thenAnswer(call -> now);
        thanks = new VillagerWindowGiftThanks(plugin,api,MindsChatPresentation.defaults(),()->true,clock);
        actions = new VillagerResidentActions(api,()->true,()->true,thanks);
    }

    VillagerGiftReceipt receipt(UUID giver, UUID sourceSession, String material, int accepted) {
        return new VillagerGiftReceipt(operation, sourceSession,operation,giver,actor,character,body,world,time,
                List.of(new ExchangeLine(new ItemKey(material),accepted)));
    }
    VillagerGiftReplay page(long head,VillagerGiftReceipt... rows) {
        return new VillagerGiftReplay(List.of(rows),new VillagerEventCursor(journal,head),head,Set.of());
    }
    void readAfter(long last,VillagerGiftReplay result) {
        when(events.replayGifts(VillagerConversationHolds.HOLDER,Optional.of(new VillagerEventCursor(journal,last)),16))
                .thenReturn(ApiResult.success(result));
    }
    void open() {
        assertEquals(Optional.of(session),actions.openGift(actor.value(),character,donor).toCompletableFuture().join());
        now = time;
    }
    void closeChest(Player who) {
        var close=mock(InventoryCloseEvent.class);
        when(close.getPlayer()).thenReturn(who);
        thanks.closed(close);
    }
    void published(String text) {
        var message=ArgumentCaptor.forClass(Component.class);
        verify(player,times(1)).sendMessage(message.capture());
        assertEquals("* Elsa to VillageGiftTest: "+text,PlainTextComponentSerializer.plainText().serialize(message.getValue()));
        verify(stranger,never()).sendMessage(any(Component.class));
        verify(server,never()).getOnlinePlayers();
        verify(player,never()).hasPermission(anyString());
    }

    @Test void elsasOriginalClosedWindowThanksOnlyHerDonorOnce() {
        var gift=receipt(donor,session,"minecraft:paper",1);
        readAfter(1,page(2,gift));
        open();
        closeChest(stranger);
        thanks.poll();
        verify(player,never()).sendMessage(any(Component.class));
        closeChest(player);
        thanks.poll(); thanks.poll();
        published("Thank you for the paper!");
        verify(task).cancel();
    }

    @Test void reportsOnlyAcceptedAmountsAndCannotUseAnOpenOrOtherPlayersGift() {
        open(); closeChest(player);
        readAfter(1,page(1)); thanks.poll(); // Native close alone, including a zero-accepted gift.
        verify(player,never()).sendMessage(any(Component.class));
        now = now.plusSeconds(2); readAfter(1,page(2,receipt(UUID.randomUUID(),session,"minecraft:bread",4))); thanks.poll();
        now = now.plusSeconds(2); readAfter(2,page(3,receipt(donor,UUID.randomUUID(),"minecraft:bread",4))); thanks.poll();
        verify(player,never()).sendMessage(any(Component.class));
        now = now.plusSeconds(2); readAfter(3,page(4,receipt(donor,session,"minecraft:bread",2))); thanks.poll();
        published("Thank you for the 2 loaves of bread!");
    }

    @Test void replayQuitAndReplacementConnectionNeverReceiveAnOldThankYou() {
        var gift=receipt(donor,session,"minecraft:paper",1);
        when(events.replayGifts(VillagerConversationHolds.HOLDER,Optional.empty(),1))
                .thenReturn(ApiResult.success(page(2,gift)));
        readAfter(2,page(2)); open(); closeChest(player); thanks.poll();
        verify(player,never()).sendMessage(any(Component.class));
        var quit=mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(player); thanks.quit(quit);
        when(server.getPlayer(donor)).thenReturn(stranger);
        readAfter(2,page(3,gift)); thanks.poll();
        verify(stranger,never()).sendMessage(any(Component.class));
        verify(player,never()).sendMessage(any(Component.class));
        verify(task).cancel();
    }
}
