package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.JdbcCharacterMemoryRepository;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.villagers.VillagerGiftHistoryTest;
import ai.epic.villagers.api.VillagerAcceptedGiftReceipt;
import ai.epic.villagers.api.VillagerGroundPickup;
import ai.epic.villagers.api.VillagerGiftReceipt;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Reopens the real SQL deal history and starts a new dialogue with the giver after an earlier conversation ends. */
final class PlayerDialogueGiftRecallTest extends PlayerDialogueTestFixture {
    @Test void aLaterConversationWithTheGiverRecallsOneOriginalLoafAfterReopenAndReplay() throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var operation = UUID.randomUUID();
        var bread = new ItemKey("minecraft:bread");
        var pickup = new VillagerGroundPickup(new PickupRequestId(UUID.randomUUID()), operation, UUID.randomUUID(), bread, 1);
        var receipt = new VillagerAcceptedGiftReceipt(operation, UUID.randomUUID(), player, new ActorId(actor), character,
                entity, UUID.randomUUID(), now.minusSeconds(10), List.of(new ExchangeLine(bread, 1)),
                VillagerAcceptedGiftReceipt.Source.AGREED_GROUND_PICKUP, Optional.empty(), Optional.of(pickup));

        var window = VillagerAcceptedGiftReceipt.window(new VillagerGiftReceipt(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), player, new ActorId(actor), character, entity, receipt.worldId(), now.minusSeconds(4),
                List.of(new ExchangeLine(new ItemKey("minecraft:paper"), 1))));

        service.open(player, entity);
        service.end(player);
        assertTrue(service.partner(player).isEmpty());
        try (var first = new JdbcCharacterMemoryRepository(database, () -> { })) {
            first.initializeSchema();
            assertEquals(MemoryWriteResult.ACCEPTED, first.rememberDeal(VillagerGiftHistoryTest.replayOne(receipt), 8));
            assertEquals(MemoryWriteResult.ACCEPTED, first.rememberDeal(VillagerGiftHistoryTest.replayOne(window), 8));
        }
        try (var reopened = new JdbcCharacterMemoryRepository(database, () -> { })) {
            reopened.initializeSchema();
            assertEquals(MemoryWriteResult.DUPLICATE, reopened.rememberDeal(VillagerGiftHistoryTest.replayOne(receipt), 8));
            when(minds.recall(any(), anyInt(), any())).thenAnswer(call -> {
                Binding binding = call.getArgument(0);
                return CompletableFuture.completedFuture(
                        reopened.recall(binding.memoryIdentity(), call.getArgument(1), call.getArgument(2)));
            });

            service.open(player, entity);
            service.say(player, entity, "Do you remember what I dropped and what I handed you?");
            drain();
            var context = requests.getLast().context();
            var history = JsonParser.parseString(context).getAsJsonObject()
                    .getAsJsonArray("what_has_happened_between_you_and_them");
            assertEquals(2, history.size());
            assertEquals(List.of("They gave me 1 paper. I received the gift through the gift window.",
                    "They gave me 1 bread. I picked the gift up from the ground."),
                    history.asList().stream().map(com.google.gson.JsonElement::getAsString).toList());
            assertFalse(context.contains(player.toString()));
            assertFalse(context.contains(operation.toString()));
            complete(0, "I remember.");
            service.end(player);

            var otherBody = addResident(player);
            service.open(player, otherBody);
            service.say(player, otherBody, "Have I given you anything?");
            drain();
            assertFalse(requests.getLast().context().contains("1 bread"));
            complete(1, "I do not recall a gift.");
            service.end(player);

            var stranger = UUID.randomUUID();
            port.targets.put(entity, target(actor, character, entity, stranger));
            service.open(stranger, entity);
            service.say(stranger, entity, "Have I given you anything?");
            drain();
            var strangersHistory = JsonParser.parseString(requests.getLast().context()).getAsJsonObject();
            assertFalse(strangersHistory.has("what_has_happened_between_you_and_them"));
        }
    }
}
