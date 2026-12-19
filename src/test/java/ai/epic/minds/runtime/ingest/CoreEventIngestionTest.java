package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.EventCursor;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.TradeService;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.villagers.AttributedResident;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of journal ingestion: cursor loading, batch admission, and cursor advance only
 * after memories commit.
 *
 * <p>Core's {@link EventService} and {@link TradeService} are mocked and a recording {@link ObservedMemoryPort} completes
 * futures under test control. No Core runtime, Villagers, Paper scheduler or database runs.
 */
final class CoreEventIngestionTest {
    private static final Instant NOON = Instant.parse("2026-10-22T12:00:00Z");
    private final EventService events = mock(EventService.class);
    private final TradeService trades = mock(TradeService.class);
    private final ai.epic.core.api.world.WorldActionService worldActions =
            mock(ai.epic.core.api.world.WorldActionService.class);
    private final RecordingMemory memory = new RecordingMemory();
    private final UUID boot = UUID.randomUUID();
    private final List<String> logged = new ArrayList<>();
    private final ActorId actor = ActorId.random();
    private final ActorId neighbour = ActorId.random();
    private final UUID character = UUID.randomUUID();
    private final UUID neighbourCharacter = UUID.randomUUID();
    private final Map<Long, ApiResult<AttributedResident>> attribution = new HashMap<>();
    private final Map<UUID, ApiResult<AttributedResident>> byActor = new HashMap<>();
    private CoreEventIngestion ingestion;

    @BeforeEach
    void ingestion() {
        ingestion = ingestion(8);
    }

    private CoreEventIngestion ingestion(int maxMemories) {
        return new CoreEventIngestion(events, trades, worldActions, memory,
                (actorId, at) -> byActor.containsKey(actorId) ? byActor.get(actorId)
                        : attribution.getOrDefault(at.getEpochSecond() - NOON.getEpochSecond(),
                                ApiResult.success(new AttributedResident(character, "Isaac"))),
                () -> true, new EventIngestionSettings(true, 40, 256, maxMemories), recordingLogger());
    }

    /** A logger that keeps each record as its level and message in {@link #logged} and prints nothing. */
    private Logger recordingLogger() {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getLevel() + " " + record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void pollWaitsForTheSavedCursorAndThenReadsAfterIt() {
        memory.loaded = new CompletableFuture<>();
        ingestion.start();
        ingestion.poll();
        verify(events, never()).replay(any(), anyInt());

        memory.loaded.complete(Optional.of(new IngestionCursor(boot, 41)));
        when(events.replay(any(), anyInt())).thenReturn(ApiResult.success(List.of()));
        ingestion.poll();
        verify(events).replay(Optional.of(new EventCursor(boot, 41)), 256);
    }

    @Test
    void cursorAdvancesToTheLastEventOnlyAfterItsMemoriesCommit() {
        start();
        replay(Optional.empty(), attack(0, 0), navigation(1));
        CompletableFuture<MemoryWriteResult> write = new CompletableFuture<>();
        memory.nextWrite = write;
        ingestion.poll();
        assertEquals(1, memory.writes.size());
        assertEquals("A player attacked me.", memory.writes.getFirst().summary,
                "the stored line names nobody: who it was is said when the memory is read");
        assertEquals(Optional.of(UUID.nameUUIDFromBytes(new byte[] {1})), memory.writes.getFirst().aboutPlayer);
        assertEquals(Optional.of("danger"), memory.writes.getFirst().topic);
        assertTrue(memory.saved.isEmpty());

        ingestion.poll();
        verify(events, times(1)).replay(any(), anyInt());

        write.complete(MemoryWriteResult.ACCEPTED);
        assertEquals(List.of(new IngestionCursor(boot, 1)), memory.saved);
        replay(Optional.of(new EventCursor(boot, 1)));
        ingestion.poll();
        verify(events).replay(Optional.of(new EventCursor(boot, 1)), 256);
    }

    @Test
    void oneCursorConsumesABusyPageWithIgnoredRepeatedAndTwoPartyEvents() {
        start();
        byActor.put(neighbour.value(), ApiResult.success(new AttributedResident(neighbourCharacter, "Mara")));
        CoreEvent[] page = new CoreEvent[256];
        for (int sequence = 0; sequence < page.length; sequence++) {
            page[sequence] = navigation(sequence);
        }
        page[17] = attack(17, 0);
        page[32] = attack(32, 1);
        page[231] = exchange(231, settled(actorParty(neighbour)), "exchange_completed", true);
        replay(Optional.empty(), page);

        try (var cursors = mockStatic(EventCursor.class, CALLS_REAL_METHODS)) {
            ingestion.poll();

            assertEquals(List.of("A player attacked me.", "Mara had 3 bread from me as a gift.", "Isaac gave me 3 bread."),
                    memory.writes.stream().map(write -> write.summary).toList());
            assertEquals(List.of(new IngestionCursor(boot, 255)), memory.saved);
            cursors.verify(() -> EventCursor.of(any(CoreEvent.class)), times(1));
        }
    }

    @Test
    void failedWriteKeepsTheCursorSoTheSameEventsReplay() {
        start();
        replay(Optional.empty(), attack(0, 0));
        memory.nextWrite = CompletableFuture.failedFuture(new IllegalStateException("db down"));
        ingestion.poll();
        assertTrue(memory.saved.isEmpty());

        ingestion.poll();
        verify(events, times(2)).replay(Optional.empty(), 256);
    }

    @Test
    void unavailableAttributionHoldsTheEventAndNotFoundDropsIt() {
        start();
        attribution.put(1L, ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_character_newer_than_event", "newer"));
        attribution.put(2L, ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable", "off"));
        replay(Optional.empty(), attack(0, 0), attack(1, 1), attack(2, 2));
        ingestion.poll();

        assertEquals(1, memory.writes.size());
        assertEquals(List.of(new IngestionCursor(boot, 1)), memory.saved);
    }

    @Test
    void repeatsInOneWindowAreOneWriteAndTheBatchStopsAtItsWriteLimit() {
        ingestion = ingestion(1);
        start();
        UUID otherPlayer = UUID.randomUUID();
        replay(Optional.empty(), attack(0, 0), attack(1, 30), event(2, 40,
                new CoreEventDetail.PlayerInteraction(otherPlayer, CoreEventDetail.InteractionAction.ATTACK)));
        ingestion.poll();

        assertEquals(1, memory.writes.size());
        assertEquals(List.of(new IngestionCursor(boot, 1)), memory.saved);
    }

    @Test
    void lostCursorResumesFromTheOldestRetainedEvent() {
        memory.loaded = CompletableFuture.completedFuture(Optional.of(new IngestionCursor(boot, 7)));
        ingestion.start();
        when(events.replay(Optional.of(new EventCursor(boot, 7)), 256))
                .thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "cursor_not_retained", "gone"));
        ingestion.poll();
        replay(Optional.empty());
        ingestion.poll();
        verify(events).replay(Optional.empty(), 256);
    }

    @Test
    void unreadableCursorKeepsIngestionOffAndCloseStopsPolling() {
        memory.loaded = CompletableFuture.failedFuture(new IllegalStateException("db down"));
        ingestion.start();
        ingestion.poll();
        verify(events, never()).replay(any(), anyInt());

        CoreEventIngestion closed = ingestion(8);
        memory.loaded = CompletableFuture.completedFuture(Optional.empty());
        closed.start();
        closed.close();
        closed.poll();
        verify(events, never()).replay(any(), anyInt());
    }

    @Test
    void aSettledExchangeIsRememberedByBothResidentsAndNamesEachOther() {
        start();
        byActor.put(neighbour.value(), ApiResult.success(new AttributedResident(neighbourCharacter, "Mara")));
        ExchangeRequestId request = settled(actorParty(neighbour));
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true));
        ingestion.poll();

        assertEquals(List.of("Mara had 3 bread from me as a gift.", "Isaac gave me 3 bread."),
                memory.writes.stream().map(write -> write.summary).toList());
        assertTrue(memory.writes.stream().allMatch(write -> write.aboutPlayer.isEmpty() && write.topic.isEmpty()),
                "an exchange between residents names no player");
        assertEquals(List.of(character, neighbourCharacter),
                memory.writes.stream().map(write -> write.characterId).toList());
        assertEquals(List.of(new IngestionCursor(boot, 0)), memory.saved);
    }

    @Test
    void aFishersCatchIsItsOwnDeedOnceAnHourAndOtherWorldActionsLeaveNothing() {
        start();
        ai.epic.core.api.world.WorldActionRequestId fished = receipt(ai.epic.core.api.world.WorldActionKind.FISH,
                java.util.Map.of(new ItemKey("minecraft:cod"), 1));
        ai.epic.core.api.world.WorldActionRequestId again = receipt(ai.epic.core.api.world.WorldActionKind.FISH,
                java.util.Map.of(new ItemKey("minecraft:cod"), 1));
        ai.epic.core.api.world.WorldActionRequestId junk = receipt(ai.epic.core.api.world.WorldActionKind.FISH,
                java.util.Map.of(new ItemKey("minecraft:bowl"), 1));
        ai.epic.core.api.world.WorldActionRequestId dug = receipt(ai.epic.core.api.world.WorldActionKind.BREAK_BLOCK,
                java.util.Map.of(new ItemKey("minecraft:dirt"), 1));
        ai.epic.core.api.world.WorldActionRequestId gone = new ai.epic.core.api.world.WorldActionRequestId(UUID.randomUUID());
        when(worldActions.receipt(gone)).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "world_action_not_found",
                "gone"));
        replay(Optional.empty(), worldAction(0, fished), worldAction(1, again), worldAction(2, junk), worldAction(3, dug),
                worldAction(4, gone));
        ingestion.poll();

        assertEquals(List.of("I caught a cod while fishing.", "I fished up a bowl."),
                memory.writes.stream().map(write -> write.summary).toList(),
                "the same catch within the hour is one memory");
        assertTrue(memory.writes.stream().allMatch(write -> write.aboutPlayer.isEmpty() && write.topic.isEmpty()
                && write.characterId.equals(character)));
        assertEquals(List.of(new IngestionCursor(boot, 4)), memory.saved);
    }

    @Test
    void aRejectedExchangeLeavesNoMemoryAndNoLedgerRead() {
        start();
        replay(Optional.empty(), exchange(0, new ExchangeRequestId(UUID.randomUUID()), "exchange_failed_cancelled", false));
        ingestion.poll();

        assertTrue(memory.writes.isEmpty());
        verify(trades, never()).completed(any());
        assertEquals(List.of(new IngestionCursor(boot, 0)), memory.saved);
    }

    @Test
    void anExchangeWithAPlayerIsRememberedOnlyByTheResident() {
        start();
        UUID player = UUID.randomUUID();
        ExchangeRequestId request = settled(new ExchangeParty(ExchangePartyKind.PLAYER, player.toString()));
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true));
        ingestion.poll();

        assertEquals(List.of("A player had 3 bread from me as a gift."), memory.writes.stream().map(write -> write.summary).toList(),
                "the stored line names nobody");
        assertEquals(Optional.of(player), memory.writes.getFirst().aboutPlayer,
                "so what the resident tells another player of it follows its own gossip rule");
        assertEquals(Optional.of("trade"), memory.writes.getFirst().topic);
    }

    @Test
    void aDelayedMarketEventCreditsTheCharacterAtTheOriginalPhysicalSettlement() {
        start();
        UUID player = UUID.randomUUID();
        UUID replacement = UUID.randomUUID();
        attribution.put(30L, ApiResult.success(new AttributedResident(replacement, "Mara")));
        ExchangeRequestId original = settled(new ExchangeParty(ExchangePartyKind.PLAYER, player.toString()));
        CoreEvent event = exchange(0, original, "exchange_completed", true);
        replay(Optional.empty(), new CoreEvent(event.sequence(), event.kind(), event.actorId(), event.stableReference(),
                event.code(), event.serverTick(), NOON.plusSeconds(30), event.detail(), boot));
        ingestion.poll();
        assertEquals(1, memory.writes.size());
        assertEquals(character, memory.writes.getFirst().characterId);
        assertEquals(Optional.of(player), memory.writes.getFirst().aboutPlayer);
        assertEquals(List.of(new IngestionCursor(boot, 0)), memory.saved);
    }

    @Test
    void aForeignReceiptCannotCreditAnyCharacterOrAdvanceTheOriginalMarketEvent() {
        start();
        ExchangeRequestId original = new ExchangeRequestId(UUID.randomUUID());
        var other = settled(new ExchangeParty(ExchangePartyKind.PLAYER, UUID.randomUUID().toString()));
        var wrong = trades.completed(other);
        when(trades.completed(original)).thenReturn(wrong);
        replay(Optional.empty(), exchange(0, original, "exchange_completed", true));
        ingestion.poll();
        assertTrue(memory.writes.isEmpty());
        assertTrue(memory.saved.isEmpty());
    }

    @Test
    void identicalPlayerTradesHaveExactDistinctSourcesAndExactReplayKeepsTheSource() {
        start();
        UUID player = UUID.randomUUID();
        ExchangeParty party = new ExchangeParty(ExchangePartyKind.PLAYER, player.toString());
        ExchangeRequestId first = settled(party);
        ExchangeRequestId second = settled(party);
        replay(Optional.empty(), exchange(0, first, "exchange_completed", true),
                exchange(1, second, "exchange_completed", true), exchange(2, first, "exchange_completed", true));
        ingestion.poll();
        assertEquals(2, memory.writes.size(), "same physical transaction is deduplicated, separate trades are not");
        assertNotEquals(memory.writes.getFirst().source.sourceId(), memory.writes.getLast().source.sourceId());
        assertEquals(List.of(new IngestionCursor(boot, 2)), memory.saved);
    }

    @Test
    void aConflictInExactCompletedPlayerFactsDoesNotAdvanceTheCursor() {
        start();
        ExchangeRequestId request = settled(new ExchangeParty(ExchangePartyKind.PLAYER, UUID.randomUUID().toString()));
        memory.nextWrite = CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT);
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true));
        ingestion.poll();
        assertTrue(memory.saved.isEmpty());
    }

    @Test
    void aReplacedCounterpartIsSomeoneAndAReplacedPartyRemembersNothing() {
        start();
        byActor.put(neighbour.value(), ApiResult.failure(ApiOutcome.NOT_FOUND, "villagers_character_newer_than_event", "newer"));
        ExchangeRequestId request = settled(actorParty(neighbour));
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true));
        ingestion.poll();

        assertEquals(List.of("Someone had 3 bread from me as a gift."), memory.writes.stream().map(write -> write.summary).toList());
    }

    @Test
    void anUnavailableCounterpartHoldsTheExchangeWithoutHalfRememberingIt() {
        start();
        byActor.put(neighbour.value(), ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_context_unavailable", "off"));
        ExchangeRequestId request = settled(actorParty(neighbour));
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true));
        ingestion.poll();

        assertTrue(memory.writes.isEmpty());
        assertTrue(memory.saved.isEmpty());
    }

    @Test
    void aSettlementGoneFromTheLedgerIsDroppedAndAnUnavailableLedgerWaits() {
        start();
        ExchangeRequestId gone = new ExchangeRequestId(UUID.randomUUID());
        when(trades.completed(gone)).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "exchange_not_completed", "gone"));
        ExchangeRequestId waiting = new ExchangeRequestId(UUID.randomUUID());
        when(trades.completed(waiting)).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "trades_unavailable", "off"));
        replay(Optional.empty(), exchange(0, gone, "exchange_completed", true), exchange(1, waiting, "exchange_completed", true));
        ingestion.poll();

        assertTrue(memory.writes.isEmpty());
        assertEquals(List.of(new IngestionCursor(boot, 0)), memory.saved);
    }

    @Test
    void anExchangesTwoLinesStayTogetherAtAWriteLimitOfOne() {
        ingestion = ingestion(1);
        start();
        byActor.put(neighbour.value(), ApiResult.success(new AttributedResident(neighbourCharacter, "Mara")));
        ExchangeRequestId request = settled(actorParty(neighbour));
        replay(Optional.empty(), exchange(0, request, "exchange_completed", true), navigation(1), attack(2, 2));
        ingestion.poll();

        assertEquals(2, memory.writes.size());
        assertEquals(List.of(new IngestionCursor(boot, 0)), memory.saved);
    }

    private ExchangeParty actorParty(ActorId id) {
        return new ExchangeParty(ExchangePartyKind.ACTOR, id.value().toString());
    }

    /** Puts a settlement in the mocked ledger: the test's actor gives the other party three bread. */
    private ExchangeRequestId settled(ExchangeParty receiver) {
        ExchangeRequestId request = new ExchangeRequestId(UUID.randomUUID());
        when(trades.completed(request)).thenReturn(ApiResult.success(new CompletedTradeRecord(request, actorParty(actor),
                receiver, List.of(new ExchangeLine(new ItemKey("minecraft:bread"), 3)), List.of(), 1, 1, NOON)));
        return request;
    }

    private CoreEvent exchange(long sequence, ExchangeRequestId request, String code, boolean completed) {
        return new CoreEvent(sequence, CoreEventKind.EXCHANGE, Optional.of(actor), Optional.of(request.value().toString()),
                code, 1, NOON, Optional.of(new CoreEventDetail.RequestEnded(CoreEventDetail.RequestFamily.EXCHANGE,
                        completed, completed ? Optional.empty() : Optional.of("cancelled"))), boot);
    }

    private ai.epic.core.api.world.WorldActionRequestId receipt(ai.epic.core.api.world.WorldActionKind kind,
                                                                java.util.Map<ItemKey, Integer> delta) {
        ai.epic.core.api.world.WorldActionRequestId request =
                new ai.epic.core.api.world.WorldActionRequestId(UUID.randomUUID());
        when(worldActions.receipt(request)).thenReturn(ApiResult.success(new ai.epic.core.api.world.WorldActionReceipt(
                request, actor, kind, new ai.epic.core.api.WorldPosition(UUID.randomUUID(), "minecraft:overworld", 1, 64, 2, 0f, 0f), "minecraft:water",
                "minecraft:water", delta, "epicai", NOON)));
        return request;
    }

    private CoreEvent worldAction(long sequence, ai.epic.core.api.world.WorldActionRequestId request) {
        return new CoreEvent(sequence, CoreEventKind.WORLD_ACTION, Optional.of(actor),
                Optional.of(request.value().toString()), "world_action_completed", 1, NOON,
                Optional.of(new CoreEventDetail.RequestEnded(CoreEventDetail.RequestFamily.WORLD_ACTION, true,
                        Optional.empty())), boot);
    }

    private void start() {
        memory.loaded = CompletableFuture.completedFuture(Optional.empty());
        ingestion.start();
    }

    private void replay(Optional<EventCursor> after, CoreEvent... page) {
        when(events.replay(after, 256)).thenReturn(ApiResult.success(List.of(page)));
    }

    private CoreEvent attack(long sequence, long secondsAfterNoon) {
        return event(sequence, secondsAfterNoon,
                new CoreEventDetail.PlayerInteraction(UUID.nameUUIDFromBytes(new byte[] {1}),
                        CoreEventDetail.InteractionAction.ATTACK));
    }

    private CoreEvent navigation(long sequence) {
        return new CoreEvent(sequence, CoreEventKind.NAVIGATION, Optional.of(actor), Optional.empty(),
                "navigation_arrived", 1, NOON, Optional.empty(), boot);
    }

    private CoreEvent event(long sequence, long secondsAfterNoon, CoreEventDetail detail) {
        // Attribution is keyed by the event's offset from noon so a test can fail one event.
        return new CoreEvent(sequence, CoreEventKind.INTERACTION, Optional.of(actor), Optional.empty(),
                "player_attacked", 1, NOON.plusSeconds(secondsAfterNoon), Optional.of(detail), boot);
    }

    @Test
    void witnessedBuildingIsStoredWithItsPlayerAndTheWitnessesOwnWordForThePlace() {
        List<String> asked = new ArrayList<>();
        ingestion = new CoreEventIngestion(events, trades, worldActions, memory,
                (actorId, at) -> ApiResult.success(new AttributedResident(character, "Isaac")),
                (actorId, characterId, x, y, z) -> {
                    asked.add(actorId + " " + characterId + " " + x + " " + y + " " + z);
                    if (x < 0) {
                        throw new IllegalStateException("private");
                    }
                    return Optional.of("by the village bell");
                }, () -> true, new EventIngestionSettings(true, 40, 256, 8), recordingLogger());
        start();
        UUID builder = UUID.nameUUIDFromBytes(new byte[] {2});
        replay(Optional.empty(),
                event(0, 0, new CoreEventDetail.WitnessedBlockActivity(builder, 12, 0, "minecraft:oak_planks", 34.5, 83.5,
                        -316.5, 10, 20)),
                event(1, 2_000, new CoreEventDetail.WitnessedBlockActivity(builder, 0, 9, "minecraft:stone", -5, 64, 0, 30,
                        40)),
                event(2, 2_010, new CoreEventDetail.WitnessedBlockActivity(builder, 1, 1, "minecraft:torch", 0, 64, 0, 50,
                        60)));

        ingestion.poll();

        assertEquals(List.of("A player was building with oak planks by the village bell.",
                "A player was breaking stone near me."), memory.writes.stream().map(write -> write.summary).toList(),
                "a place that cannot be worded reads near me, and a block or two is not remembered");
        assertEquals(Optional.of(builder), memory.writes.getFirst().aboutPlayer);
        assertEquals(Optional.of("places"), memory.writes.getFirst().topic);
        assertEquals(List.of(actor.value() + " " + character + " 34.5 83.5 -316.5",
                actor.value() + " " + character + " -5.0 64.0 0.0"), asked, "the place is asked of the witness, by its own village");
    }

    @Test
    void aBatchThatStoredAMemoryLogsItsCountsAndABatchOfRepeatsIsSilent() {
        start();
        replay(Optional.empty(), attack(0, 0));
        ingestion.poll();
        assertEquals(List.of("INFO Event memories: stored=1 about_players=1 known=0 refused=0 cursor=" + boot + ":0"),
                logged, "counts and the cursor only, never the line that was stored");

        logged.clear();
        replay(Optional.of(new EventCursor(boot, 0)), attack(1, 1));
        memory.nextWrite = CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE);
        ingestion.poll();
        assertEquals(List.of(), logged, "a repeat storage already held is no news");
        assertEquals(new IngestionCursor(boot, 1), memory.saved.getLast(), "its cursor still moves on");

        replay(Optional.of(new EventCursor(boot, 1)), attack(2, 2));
        memory.nextWrite = CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT);
        ingestion.poll();
        assertEquals(List.of(), logged, "nor is a repeat whose wording differs from the one held for its window");
    }

    /** Records admitted writes and saved cursors; futures complete immediately unless overridden. */
    private static final class RecordingMemory implements ObservedMemoryPort {
        private final List<Write> writes = new ArrayList<>();
        private final List<IngestionCursor> saved = new ArrayList<>();
        private CompletableFuture<Optional<IngestionCursor>> loaded = CompletableFuture.completedFuture(Optional.empty());
        private CompletableFuture<MemoryWriteResult> nextWrite;

        @Override
        public CompletableFuture<MemoryWriteResult> rememberObserved(
                UUID actorId, UUID characterId, ActorMemorySource source, String summary, Optional<UUID> aboutPlayer,
                Optional<String> topic) {
            writes.add(new Write(characterId, source, summary, aboutPlayer, topic));
            CompletableFuture<MemoryWriteResult> result = nextWrite == null
                    ? CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED) : nextWrite;
            nextWrite = null;
            return result;
        }

        @Override
        public CompletableFuture<MemoryWriteResult> rememberDeal(ai.epic.minds.memory.PlayerDealRecord deal) {
            var fact = deal.asMemory();
            return rememberObserved(deal.actorId(), deal.memoryIdentity(), fact.source(), fact.summary(),
                    fact.counterpart(), fact.topic());
        }

        @Override
        public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId) {
            return loaded;
        }

        @Override
        public CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor) {
            saved.add(cursor);
            return CompletableFuture.completedFuture(null);
        }
    }

    private record Write(UUID characterId, ActorMemorySource source, String summary, Optional<UUID> aboutPlayer,
                         Optional<String> topic) {
    }
}
