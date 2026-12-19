package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of which exchanges become memories, their lines from each side and coalescing ids.
 *
 * <p>Records are built from Core's public types only; no Core runtime, Paper server or database
 * is involved.
 */
final class ExchangeMemoryPolicyTest {
    private static final Instant NOON = Instant.parse("2026-10-22T12:00:00Z");
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();

    @Test
    void onlyACompletedExchangeWithAReadableReferenceCounts() {
        UUID request = UUID.randomUUID();
        assertEquals(Optional.of(new ExchangeRequestId(request)),
                ExchangeMemoryPolicy.completedExchange(event(CoreEventKind.EXCHANGE, CoreEventDetail.RequestFamily.EXCHANGE,
                        true, request.toString())));
        assertTrue(ExchangeMemoryPolicy.completedExchange(event(CoreEventKind.EXCHANGE, CoreEventDetail.RequestFamily.EXCHANGE,
                false, request.toString())).isEmpty());
        assertTrue(ExchangeMemoryPolicy.completedExchange(event(CoreEventKind.EXCHANGE, CoreEventDetail.RequestFamily.EXCHANGE,
                true, "not-a-uuid")).isEmpty());
        assertTrue(ExchangeMemoryPolicy.completedExchange(event(CoreEventKind.INVENTORY, CoreEventDetail.RequestFamily.PICKUP,
                true, request.toString())).isEmpty());
    }

    @Test
    void eachSideRemembersItsOwnDirection() {
        List<ExchangeMemoryPolicy.Perspective> views = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), lines("minecraft:iron_sword", 1), List.of()));
        assertEquals(first, views.get(0).actorId());
        assertEquals("Mara had 1 iron sword from me as a gift.", views.get(0).summary(Optional.of("Mara")));
        assertEquals(Optional.of(second), views.get(0).counterpartActor());
        assertEquals(second, views.get(1).actorId());
        assertEquals("Isaac gave me 1 iron sword.", views.get(1).summary(Optional.of("Isaac")));
    }

    @Test
    void aTwoWayTradeNamesBothSidesAndOnlyActorsRemember() {
        UUID player = UUID.randomUUID();
        List<ExchangeMemoryPolicy.Perspective> views = ExchangeMemoryPolicy.perspectives(record(
                new ExchangeParty(ExchangePartyKind.PLAYER, player.toString()), actor(second),
                lines("minecraft:emerald", 2), lines("minecraft:bread", 6)));
        assertEquals(1, views.size());
        assertEquals(Optional.of(player), views.getFirst().counterpartPlayer());
        assertEquals("A player traded me 2 emerald for my 6 bread.", views.getFirst().summary(Optional.empty()));
        assertEquals("A player traded me 2 emerald for my 6 bread.", views.getFirst().summary(Optional.of("Sam")),
                "a player is never named in the stored line, whatever name is offered");
    }

    @Test
    void theOtherPartyIsTheOneWhoActsInEveryLineOfATrade() {
        List<ExchangeMemoryPolicy.Perspective> sale = ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second),
                lines("minecraft:spruce_log", 1), lines("minecraft:emerald", 2)));
        assertEquals("Mara traded me 2 emerald for my 1 spruce log.", sale.get(0).summary(Optional.of("Mara")));
        assertEquals("Isaac traded me 1 spruce log for my 2 emerald.", sale.get(1).summary(Optional.of("Isaac")));

        List<ExchangeMemoryPolicy.Perspective> swap = ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second),
                lines("minecraft:sweet_berries", 12), lines("minecraft:wooden_shovel", 1)));
        assertEquals("Mara traded me 1 wooden shovel for my 12 sweet berries.", swap.get(0).summary(Optional.of("Mara")));
        assertEquals("Isaac traded me 12 sweet berries for my 1 wooden shovel.", swap.get(1).summary(Optional.of("Isaac")));

        ExchangeMemoryPolicy.Perspective change = ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second),
                lines("minecraft:emerald", 1), lines("minecraft:emerald", 1))).getFirst();
        assertEquals("Mara traded me 1 emerald for my 1 emerald.", change.summary(Optional.of("Mara")),
                "emeralds for emeralds is no sale either way");
    }

    @Test
    void everyLineInWhichTheCharacterCameBySomethingIsPleasingAndAPresentGivenAwayIsNot() {
        List<ExchangeMemoryPolicy.Perspective> sale = ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second),
                lines("minecraft:spruce_log", 1), lines("minecraft:emerald", 2)));
        List<ExchangeMemoryPolicy.Perspective> swap = ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second),
                lines("minecraft:sweet_berries", 12), lines("minecraft:wooden_shovel", 1)));
        List<ExchangeMemoryPolicy.Perspective> present = ExchangeMemoryPolicy.perspectives(record(actor(first),
                actor(second), lines("minecraft:bread", 3), List.of()));
        ExchangeMemoryPolicy.Perspective player = ExchangeMemoryPolicy.perspectives(record(actor(first),
                new ExchangeParty(ExchangePartyKind.PLAYER, UUID.randomUUID().toString()), List.of(),
                lines("minecraft:bread", 3))).getFirst();

        for (ExchangeMemoryPolicy.Perspective pleasing : List.of(sale.get(0), sale.get(1), swap.get(0), swap.get(1),
                present.get(1), player)) {
            assertTrue(ExchangeMemoryPolicy.pleasing(stored(pleasing.summary(Optional.of("Mara")), true)),
                    pleasing.summary(Optional.of("Mara")));
        }
        assertFalse(ExchangeMemoryPolicy.pleasing(stored(present.get(0).summary(Optional.of("Mara")), true)),
                "a present given away");
        assertTrue(ExchangeMemoryPolicy.pleasing(stored("Mara traded with me.", true)), "the line of a long exchange");
        assertFalse(ExchangeMemoryPolicy.pleasing(stored(sale.get(0).summary(Optional.of("Mara")), false)),
                "the same words in a conversation memory");
    }

    @Test
    void unnamedCounterpartsReadSomeoneAndEmptyExchangesLeaveNothing() {
        ExchangeMemoryPolicy.Perspective receiver = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), lines("minecraft:bread", 1), List.of())).get(1);
        assertEquals("Someone gave me 1 bread.", receiver.summary(Optional.empty()));
        assertTrue(ExchangeMemoryPolicy.perspectives(record(actor(first), actor(second), List.of(), List.of())).isEmpty());
    }

    @Test
    void longExchangesStayInsideTheMemoryBound() {
        List<ExchangeLine> many = List.of(line("minecraft:bread", 1), line("minecraft:wheat", 2),
                line("minecraft:apple", 3), line("minecraft:carrot", 4));
        ExchangeMemoryPolicy.Perspective view = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), many, List.of())).getFirst();
        assertEquals("Mara had 1 bread, 2 wheat, 3 apple and other things from me as a gift.",
                view.summary(Optional.of("Mara")));

        String huge = "modded:" + "x".repeat(100);
        List<ExchangeLine> long3 = List.of(line(huge + "a", 1), line(huge + "b", 1), line(huge + "c", 1));
        ExchangeMemoryPolicy.Perspective wide = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), long3, long3)).getFirst();
        assertEquals("Mara traded with me.", wide.summary(Optional.of("Mara")));
        assertTrue(wide.summary(Optional.of("Mara")).length() <= ActorMemoryEntry.MAX_SUMMARY_CHARACTERS);
    }

    @Test
    void repeatsOfOneGiftCoalesceWithinItsWindowButNewPeopleOrItemsDoNot() {
        ExchangeMemoryPolicy.Perspective bread = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), lines("minecraft:bread", 3), List.of())).getFirst();
        ExchangeMemoryPolicy.Perspective moreBread = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), lines("minecraft:bread", 5), List.of())).getFirst();
        ExchangeMemoryPolicy.Perspective wheat = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(second), lines("minecraft:wheat", 3), List.of())).getFirst();
        ExchangeMemoryPolicy.Perspective other = ExchangeMemoryPolicy.perspectives(
                record(actor(first), actor(UUID.randomUUID()), lines("minecraft:bread", 3), List.of())).getFirst();
        Instant sameWindow = NOON.plusSeconds(60);

        assertEquals(bread.sourceId(character, NOON), moreBread.sourceId(character, sameWindow));
        assertNotEquals(bread.sourceId(character, NOON), wheat.sourceId(character, NOON));
        assertNotEquals(bread.sourceId(character, NOON), other.sourceId(character, NOON));
        assertNotEquals(bread.sourceId(character, NOON), bread.sourceId(character, NOON.plusSeconds(1800)));
        assertNotEquals(bread.sourceId(character, NOON), bread.sourceId(UUID.randomUUID(), NOON));
    }

    /** A line as event ingestion stores it, or as a conversation memory when {@code event} is false. */
    private ActorMemoryEntry stored(String line, boolean event) {
        return new ActorMemoryEntry(UUID.randomUUID(), character, new ActorMemorySource(UUID.randomUUID(),
                event ? ActorMemorySource.Kind.OBSERVED_EVENT : ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON),
                line, NOON);
    }

    private static ExchangeParty actor(UUID id) {
        return new ExchangeParty(ExchangePartyKind.ACTOR, id.toString());
    }

    private static ExchangeLine line(String item, int amount) {
        return new ExchangeLine(new ItemKey(item), amount);
    }

    private static List<ExchangeLine> lines(String item, int amount) {
        return List.of(line(item, amount));
    }

    private static CompletedTradeRecord record(ExchangeParty first, ExchangeParty second,
                                               List<ExchangeLine> firstToSecond, List<ExchangeLine> secondToFirst) {
        return new CompletedTradeRecord(new ExchangeRequestId(UUID.randomUUID()), first, second, firstToSecond, secondToFirst,
                1, 1, NOON);
    }

    private static CoreEvent event(CoreEventKind kind, CoreEventDetail.RequestFamily family, boolean completed, String reference) {
        return new CoreEvent(1, kind, Optional.empty(), Optional.of(reference), "code", 1, NOON,
                Optional.of(new CoreEventDetail.RequestEnded(family, completed, Optional.empty())), UUID.randomUUID());
    }
}
