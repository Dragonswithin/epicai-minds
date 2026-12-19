package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.minds.runtime.ingest.ExchangeMemoryPolicy;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerEventService;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import ai.epic.villagers.api.VillagerMerchantReplay;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Compares an original physical result recovered privately to the same operation's normal market history. */
public final class VillagerMerchantHistoryTest {
    /** Reads one retained settlement through the same private adapter Minds opens after a restart. */
    public static PlayerDealRecord replayOne(VillagerMerchantReceipt receipt) {
        var api = mock(EpicAiVillagersApi.class);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        var cursor = new VillagerEventCursor(UUID.randomUUID(), 1);
        when(events.replayMerchants(VillagerConversationHolds.HOLDER, Optional.empty(), 1))
                .thenReturn(ApiResult.success(new VillagerMerchantReplay(List.of(receipt), cursor, 1, Set.of())));
        return new VillagerMerchantHistory(api, () -> true, () -> true, true)
                .after(Optional.empty(), 1).orElseThrow().entries().getFirst().deal();
    }

    @Test void aColdOriginalAndLivePublicationYieldTheSameFactAndIdentity() {
        var api = mock(EpicAiVillagersApi.class);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        var cursor = new VillagerEventCursor(UUID.randomUUID(), 9);
        var actor = ActorId.random();
        var player = UUID.randomUUID();
        var original = UUID.randomUUID();
        var character = UUID.randomUUID();
        var settled = Instant.parse("2026-11-18T11:02:03.123456789Z");
        var paid = List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 2));
        var received = new ExchangeLine(new ItemKey("minecraft:bread"), 3);
        var ownerReceipt = new VillagerMerchantReceipt(original, UUID.randomUUID(), player, actor, character,
                UUID.randomUUID(), UUID.randomUUID(), settled, paid, received);
        when(events.replayMerchants(VillagerConversationHolds.HOLDER, Optional.empty(), 8))
                .thenReturn(ApiResult.success(new VillagerMerchantReplay(List.of(ownerReceipt), cursor, 9,
                        Set.of(VillagerMerchantReplay.Gap.SOURCE_REPLACED))));
        var source = new VillagerMerchantHistory(api, () -> true, () -> true, false);
        var cold = source.after(Optional.empty(), 8).orElseThrow();
        assertEquals(new IngestionCursor(cursor.sourceId(), 9), cold.next());
        assertEquals(Set.of("SOURCE_REPLACED"), cold.gaps());
        var entry = cold.entries().getFirst();
        assertEquals(ownerReceipt.worldId(), entry.world());
        var deal = entry.deal();
        assertEquals(original, deal.transactionId());
        assertEquals(character, deal.memoryIdentity());
        assertEquals(player, deal.playerId());
        assertEquals(settled, deal.completedAt());
        assertEquals(List.of(new PlayerDealRecord.Item("minecraft:bread", 3)), deal.gave());
        assertEquals(List.of(new PlayerDealRecord.Item("minecraft:emerald", 2)), deal.got());
        var market = new CompletedTradeRecord(new ExchangeRequestId(original),
                new ExchangeParty(ExchangePartyKind.ACTOR, actor.value().toString()),
                new ExchangeParty(ExchangePartyKind.PLAYER, player.toString()), List.of(received), paid, 5, 2, settled);
        var live = ExchangeMemoryPolicy.perspectives(market).getFirst().playerDeal(original, character, settled);
        assertEquals(live, deal);
        assertEquals(live.asMemory(), deal.asMemory());
        var storeReceipt = new VillagerMerchantReceipt(original, ownerReceipt.sessionId(), player, actor, character,
                ownerReceipt.bodyId(), ownerReceipt.worldId(), settled, paid, received, VillagerMerchantReceipt.StockSource.VILLAGE_STORE);
        when(events.replayMerchants(VillagerConversationHolds.HOLDER, Optional.empty(), 8))
                .thenReturn(ApiResult.success(new VillagerMerchantReplay(List.of(storeReceipt), cursor, 9, Set.of())));
        var store = new VillagerMerchantHistory(api, () -> true, () -> true, true)
                .after(Optional.empty(), 8).orElseThrow().entries().getFirst().deal();
        assertEquals(live.fromVillageStore(), store);
        assertEquals("A player traded 2 emerald for 3 bread from the village's supplies.", store.summary());
        var legacy = new ai.epic.minds.memory.PlayerDealRecord(store.transactionId(), store.actorId(), store.memoryIdentity(),
                store.playerId(), store.completedAt(), store.gave(), store.got(), "A player bought 3 bread at the village store for 2 emerald.");
        assertEquals(store.asMemory(), legacy.asMemory());
        assertTrue(legacy.summary().contains("at the village store"));
        assertEquals(live.asMemory().source(), store.asMemory().source());
        verify(events, never()).replayGifts(any(), any(), anyInt());
    }

    @Test void absentAndQueuedHistoryCannotSupplyReceipts() {
        var api = mock(EpicAiVillagersApi.class);
        assertTrue(new VillagerMerchantHistory(api, () -> true, () -> false, false).after(Optional.empty(), 1).isEmpty());
        assertTrue(new VillagerMerchantHistory(api, () -> false, () -> true, false).after(Optional.empty(), 1).isEmpty());
        verifyNoInteractions(api);
        var events = mock(VillagerEventService.class);
        when(api.events()).thenReturn(events);
        var cursor = new VillagerEventCursor(UUID.randomUUID(), 0);
        when(events.replayMerchants(any(), any(), anyInt())).thenReturn(
                ApiResult.accepted(new VillagerMerchantReplay(List.of(), cursor, 0, Set.of())));
        assertTrue(new VillagerMerchantHistory(api, () -> true, () -> true, false).after(Optional.empty(), 1).isEmpty());
    }
}
