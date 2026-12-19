package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.JdbcCharacterMemoryRepository;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.villagers.VillagerMerchantHistoryTest;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Exercises a later conversation after a merchant result was settled without a dialogue session. */
final class PlayerDialogueMerchantRecallTest extends PlayerDialogueTestFixture {
    @Test void replayedBarterAppearsOnceWithTheRightDirectionForTheOriginalTradingPartner() throws Exception {
        var database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var payment = new ExchangeLine(new ItemKey("minecraft:bread"), 2);
        var output = new ExchangeLine(new ItemKey("minecraft:rabbit"), 1);
        var receipt = new VillagerMerchantReceipt(UUID.randomUUID(), UUID.randomUUID(), player, new ActorId(actor),
                character, entity, UUID.randomUUID(), now.minusSeconds(30), List.of(payment), output);

        try (var first = new JdbcCharacterMemoryRepository(database, () -> {})) {
            first.initializeSchema();
            assertEquals(MemoryWriteResult.ACCEPTED, first.rememberDeal(VillagerMerchantHistoryTest.replayOne(receipt), 8));
        }
        try (var reopened = new JdbcCharacterMemoryRepository(database, () -> {})) {
            reopened.initializeSchema();
            assertEquals(MemoryWriteResult.DUPLICATE, reopened.rememberDeal(VillagerMerchantHistoryTest.replayOne(receipt), 8));
            when(minds.recall(any(), anyInt(), any())).thenAnswer(call -> {
                Binding binding = call.getArgument(0);
                return CompletableFuture.completedFuture(reopened.recall(binding.memoryIdentity(),
                        call.getArgument(1), call.getArgument(2)));
            });
            service.open(player, entity);
            service.say(player, entity, "What did we trade?");
            drain();
            var prompt = JsonParser.parseString(requests.getLast().context()).getAsJsonObject();
            var deals = prompt.getAsJsonArray("what_has_happened_between_you_and_them");
            assertEquals(1, deals.size());
            assertEquals("They traded me 2 bread for 1 rabbit.", deals.get(0).getAsString());
            complete(0, "I remember your bread.");
            service.end(player);

            var stranger = UUID.randomUUID();
            port.targets.put(entity, target(actor, character, entity, stranger));
            service.open(stranger, entity);
            service.say(stranger, entity, "What did we trade?");
            drain();
            var other = JsonParser.parseString(requests.getLast().context()).getAsJsonObject();
            assertFalse(other.has("what_has_happened_between_you_and_them"));
        }
    }
}
