package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.minds.memory.PlayerDealRecord.GiftHandover;
import ai.epic.minds.runtime.ingest.PrivateDealReplay;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerGiftReceipt;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * On the server thread, reads Villagers' private accepted gifts for the original resident and donor.
 * The expanded 6.7 feed includes authoritative ground pickups and preserves a window close's original
 * operation across upgrades. Older providers expose only completed gift windows.
 * Only the published handover, physical quantities and settlement times enter the memory lane. Nothing is inferred
 * from a current resident, inventory, window opening, player chat or a still-pending return.
 */
final class VillagerGiftHistory implements PrivateDealReplay.Gifts {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;
    private final boolean includesGroundGifts;

    VillagerGiftHistory(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available, boolean includesGroundGifts) {
        this.includesGroundGifts = includesGroundGifts;
        this.api = Objects.requireNonNull(api);
        this.serverThread = Objects.requireNonNull(serverThread);
        this.available = Objects.requireNonNull(available);
    }

    @Override public boolean includesGroundGifts() { return includesGroundGifts; }

    @Override
    public Optional<PrivateDealReplay.Page> after(Optional<IngestionCursor> cursor, int limit) {
        if (!serverThread.getAsBoolean() || !available.getAsBoolean() || limit < 1 || limit > PrivateDealReplay.PAGE_SIZE) {
            return Optional.empty();
        }
        var saved = cursor.map(value -> new VillagerEventCursor(value.runId(), value.sequence()));
        if (includesGroundGifts) {
            return AcceptedGifts.after(api, saved, limit);
        }
        var result = api.events().replayGifts(VillagerConversationHolds.HOLDER, saved, limit);
        if (!result.succeeded()) {
            return Optional.empty();
        }
        var page = result.value().orElseThrow();
        return Optional.of(new PrivateDealReplay.Page(new IngestionCursor(page.nextCursor().sourceId(), page.nextCursor().sequence()),
                page.receipts().stream().map(VillagerGiftHistory::entry).toList(),
                page.gaps().stream().map(Enum::name).collect(Collectors.toUnmodifiableSet())));
    }

    private static PrivateDealReplay.Entry entry(VillagerGiftReceipt receipt) {
        return entry(receipt.operationId(), receipt.actorId().value(), receipt.identityId(), receipt.worldId(),
                receipt.playerId(), receipt.acceptedAt(), receipt.delivered(), GiftHandover.WINDOW_CLOSE);
    }

    private static PrivateDealReplay.Entry entry(UUID operation, UUID actor, UUID character, UUID world,
                                                 UUID donor, Instant settled, List<ExchangeLine> delivered, GiftHandover handover) {
        var items = delivered.stream().map(line -> new PlayerDealRecord.Item(line.item().value(), line.amount())).toList();
        return new PrivateDealReplay.Entry(world, PlayerDealRecord.receivedGift(operation, actor, character,
                donor, settled, items, handover).orElseThrow());
    }

    /** Resolves the expanded replay API only when the installed Villagers owner supports it. */
    private static final class AcceptedGifts {
        private static Optional<PrivateDealReplay.Page> after(EpicAiVillagersApi api, Optional<VillagerEventCursor> saved, int limit) {
            var result = api.events().replayAcceptedGifts(VillagerConversationHolds.HOLDER, saved, limit);
            if (!result.succeeded()) { return Optional.empty(); }
            var page = result.value().orElseThrow();
            var entries = page.receipts().stream().map(receipt -> entry(receipt.operationId(), receipt.actorId().value(),
                    receipt.identityId(), receipt.worldId(), receipt.playerId(), receipt.acceptedAt(), receipt.delivered(),
                    switch (receipt.source()) {
                        case WINDOW_CLOSE -> GiftHandover.WINDOW_CLOSE;
                        case AGREED_GROUND_PICKUP -> GiftHandover.AGREED_GROUND_PICKUP;
                    })).toList();
            return Optional.of(new PrivateDealReplay.Page(new IngestionCursor(page.nextCursor().sourceId(), page.nextCursor().sequence()),
                    entries, page.gaps().stream().map(Enum::name).collect(Collectors.toUnmodifiableSet())));
        }
    }
}
