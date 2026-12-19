package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerAcceptedGiftReceipt;
import ai.epic.villagers.api.VillagerAcceptedGiftReplay;
import ai.epic.villagers.api.VillagerGroundPickup;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerEventService;
import ai.epic.villagers.api.VillagerGiftReceipt;
import ai.epic.villagers.api.VillagerGiftReplay;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Projects real Villagers API receipt values without touching a player, resident, provider, name or inventory. */
public final class VillagerGiftHistoryTest {
    private static final UUID GIFT_SOURCE = UUID.randomUUID();

    /** Exposes the real private adapter to the separate fresh-dialogue integration fixture. */
    public static PlayerDealRecord replayOne(VillagerAcceptedGiftReceipt original) {
        var api = mock(EpicAiVillagersApi.class);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        var page = new VillagerAcceptedGiftReplay(List.of(original), new VillagerEventCursor(GIFT_SOURCE, 1), 1, Set.of());
        when(events.replayAcceptedGifts(VillagerConversationHolds.HOLDER, Optional.empty(), 1))
                .thenReturn(ApiResult.success(page));
        return new VillagerGiftHistory(api, () -> true, () -> true, true)
                .after(Optional.empty(), 1).orElseThrow().entries().getFirst().deal();
    }

    @Test void onlyActualDeliveredReceiptLinesAreBoundToTheirOriginalPartiesAndSource() {
        var api = mock(EpicAiVillagersApi.class);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        UUID source = UUID.randomUUID();
        var cursor = new VillagerEventCursor(source, 1);
        var receipt = new VillagerGiftReceipt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new ActorId(UUID.randomUUID()), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.EPOCH,
                List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 2)));
        when(events.replayGifts(VillagerConversationHolds.HOLDER, Optional.empty(), 8))
                .thenReturn(ApiResult.success(new VillagerGiftReplay(List.of(receipt), cursor, 1, Set.of())));
        var reader = new VillagerGiftHistory(api, () -> true, () -> true, false);
        var page = reader.after(Optional.empty(), 8).orElseThrow();
        assertEquals(new IngestionCursor(source, 1), page.next());
        assertEquals(receipt.worldId(), page.entries().getFirst().world());
        var gift = page.entries().getFirst().deal();
        assertEquals(receipt.operationId(), gift.transactionId());
        assertEquals(receipt.actorId().value(), gift.actorId());
        assertEquals(receipt.identityId(), gift.memoryIdentity());
        assertEquals(receipt.playerId(), gift.playerId());
        assertEquals(receipt.acceptedAt(), gift.completedAt());
        assertEquals(List.of(new PlayerDealRecord.Item("minecraft:bread", 2)), gift.got());
        assertEquals(List.of(), gift.gave());
        assertEquals("A player gave me 2 bread. I received the gift through the gift window.", gift.summary());
        when(events.replayGifts(any(), eq(Optional.of(cursor)), anyInt()))
                .thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "gift_history_unavailable", "Unavailable"));
        assertTrue(reader.after(Optional.of(page.next()), 8).isEmpty());
        verify(api, times(2)).events();
        verifyNoMoreInteractions(api);
    }

    @Test void theGroundGiftUsesTheOriginalPickupReceiptAndTimeWhileWindowGiftsKeepTheirExistingIdentity() {
        var api = mock(EpicAiVillagersApi.class);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        var cursor = new VillagerEventCursor(UUID.randomUUID(), 2);
        var bread = new ItemKey("minecraft:bread");
        var pickup = new VillagerGroundPickup(new PickupRequestId(UUID.randomUUID()), UUID.randomUUID(), UUID.randomUUID(), bread, 1);
        var donor = UUID.randomUUID();
        var recipient = new ActorId(UUID.randomUUID());
        var character = UUID.randomUUID();
        var world = UUID.randomUUID();
        var body = UUID.randomUUID();
        var settled = Instant.parse("2026-11-19T00:00:00.123456789Z");
        var ground = new VillagerAcceptedGiftReceipt(pickup.receiptId(), UUID.randomUUID(), donor, recipient, character,
                body, world, settled, List.of(new ExchangeLine(bread, 1)),
                VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP, Optional.empty(), Optional.of(pickup));
        var window = new VillagerGiftReceipt(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), donor, recipient,
                character, body, world, settled.minusSeconds(3), List.of(new ExchangeLine(bread, 2)));
        when(events.replayAcceptedGifts(VillagerConversationHolds.HOLDER, Optional.empty(), 2)).thenReturn(ApiResult.success(
                new VillagerAcceptedGiftReplay(List.of(VillagerAcceptedGiftReceipt.window(window), ground), cursor, 2, Set.of())));
        var source = new VillagerGiftHistory(api, () -> true, () -> true, true);
        var page = source.after(Optional.empty(), 2).orElseThrow();
        assertEquals(new IngestionCursor(cursor.sourceId(), 2), page.next());
        assertTrue(page.gaps().isEmpty());
        assertEquals(List.of(window.operationId(), pickup.receiptId()), page.entries().stream().map(e -> e.deal().transactionId()).toList());
        assertEquals(PlayerDealRecord.GiftHandover.WINDOW_CLOSE, page.entries().getFirst().deal().giftHandover());
        var actual = page.entries().getLast();
        assertEquals(world, actual.world());
        assertEquals(PlayerDealRecord.receivedGift(pickup.receiptId(), recipient.value(), character, donor, settled,
                List.of(new PlayerDealRecord.Item("minecraft:bread", 1)), PlayerDealRecord.GiftHandover.AGREED_GROUND_PICKUP)
                .orElseThrow(), actual.deal());
        assertNotEquals(ground.offerId(), actual.deal().transactionId());
        assertNotEquals(pickup.itemEntityId(), actual.deal().transactionId());
        assertTrue(source.includesGroundGifts());
        verify(events, never()).replayGifts(any(), any(), anyInt());
        verify(api).events();
        verifyNoMoreInteractions(api);
    }

    @Test void aWorkerOrDisabledPluginCannotReadThePrivateJournal() {
        var api = mock(EpicAiVillagersApi.class);
        assertTrue(new VillagerGiftHistory(api, () -> false, () -> true, false).after(Optional.empty(), 1).isEmpty());
        assertTrue(new VillagerGiftHistory(api, () -> true, () -> false, false).after(Optional.empty(), 1).isEmpty());
        verifyNoInteractions(api);
    }
}
