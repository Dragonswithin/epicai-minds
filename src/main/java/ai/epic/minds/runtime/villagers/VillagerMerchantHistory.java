package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.runtime.ingest.ExchangeMemoryPolicy;
import ai.epic.minds.runtime.ingest.PrivateDealReplay;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * Reads settled native result takes from Villagers' holder-private API on the server thread.
 * Each immutable row carries the original player, character, actual payment and delivered result,
 * so the same physical operation produces the same memory through {@link ExchangeMemoryPolicy}
 * even when a server restart interrupted Core's live event. Villagers 6.4 also identifies village
 * Store sales so the remembered payment can be attributed to the village. Older receipts describe
 * the carried-stock sales supported by that API. Offers and container closes supply no fact.
 */
final class VillagerMerchantHistory implements PrivateDealReplay.Merchants {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;
    private final boolean hasStockSource;

    VillagerMerchantHistory(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available, boolean hasStockSource) {
        this.hasStockSource = hasStockSource;
        this.api = Objects.requireNonNull(api);
        this.serverThread = Objects.requireNonNull(serverThread);
        this.available = Objects.requireNonNull(available);
    }

    @Override
    public Optional<PrivateDealReplay.Page> after(Optional<IngestionCursor> cursor, int limit) {
        if (!serverThread.getAsBoolean() || !available.getAsBoolean() || limit < 1 || limit > PrivateDealReplay.PAGE_SIZE) {
            return Optional.empty();
        }
        var result = api.events().replayMerchants(VillagerConversationHolds.HOLDER,
                cursor.map(saved -> new VillagerEventCursor(saved.runId(), saved.sequence())), limit);
        if (result.outcome() != ApiOutcome.SUCCESS) { return Optional.empty(); }
        var page = result.value().orElseThrow();
        return Optional.of(new PrivateDealReplay.Page(
                new IngestionCursor(page.nextCursor().sourceId(), page.nextCursor().sequence()),
                page.receipts().stream().map(this::entry).toList(),
                page.gaps().stream().map(Enum::name).collect(Collectors.toUnmodifiableSet())));
    }

    private PrivateDealReplay.Entry entry(VillagerMerchantReceipt original) {
        var buyer = new ExchangeParty(ExchangePartyKind.PLAYER, original.playerId().toString());
        var seller = new ExchangeMemoryPolicy.Perspective(original.actorId().value(), buyer,
                List.of(original.playerReceived()), original.playerPaid());
        var deal = seller.playerDeal(original.operationId(), original.identityId(), original.settledAt());
        boolean fromStore = hasStockSource && original.source() == VillagerMerchantReceipt.StockSource.VILLAGE_STORE;
        return new PrivateDealReplay.Entry(original.worldId(), fromStore ? deal.fromVillageStore() : deal);
    }
}
