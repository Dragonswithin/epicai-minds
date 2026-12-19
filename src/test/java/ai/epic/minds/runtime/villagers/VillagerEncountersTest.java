package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Cause;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Deal;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Encounter;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Goods;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerDealId;
import ai.epic.villagers.api.VillagerDealOutcome;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterParty;
import ai.epic.villagers.api.VillagerEncounterService;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that Villagers' encounters are projected into Minds' own values, that a trade is
 * reported only once its bargain has ended and with how it ended, that an encounter with nothing
 * to put words to is left out without hiding the others, that an
 * extension asks only for the time still missing, and that nothing reaches the mocked provider
 * off the server thread or after it is lost. Tests this consumer's use of the public contract,
 * not the Villagers implementation.
 */
final class VillagerEncountersTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerEncounterService service = mock(VillagerEncounterService.class);
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicBoolean available = new AtomicBoolean(true);
    private final AtomicLong tick = new AtomicLong(10_000);
    private final VillagerEncounterId id = new VillagerEncounterId(UUID.randomUUID());
    private final VillagerEncounterParty giver = new VillagerEncounterParty(ActorId.random(), UUID.randomUUID());
    private final VillagerEncounterParty taker = new VillagerEncounterParty(ActorId.random(), UUID.randomUUID());
    private final VillagerEncounters encounters = new VillagerEncounters(api, main::get, available::get, tick::get);

    @BeforeEach
    void provider() {
        when(api.encounters()).thenReturn(service);
    }

    @Test
    void joinedEncounterUsesOnlyItsOriginalPlayerPairAndTokenThroughRenewalAndRetirement() {
        var participants = new VillagerEncounterParticipants(api, main::get, available::get);
        var meeting = new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.PASSING, 9_900, 10_070);
        var original = new Encounter(id.value(), giver.actorId().value(), giver.identityId(), taker.actorId().value(),
                taker.identityId(), Cause.PASSING, 70);
        UUID player = UUID.randomUUID();
        var accepted = new ai.epic.villagers.api.VillagerEncounterJoin(UUID.randomUUID(), player, meeting, 11_200);
        var holder = VillagerConversationHolds.HOLDER;
        when(service.join(holder, id, giver.actorId(), player, 1200)).thenReturn(ApiResult.success(accepted));
        var lease = participants.join(original, giver.actorId().value(), player, 1200).orElseThrow();
        when(service.renewJoin(holder, accepted.joinId(), player, 1200)).thenReturn(ApiResult.success(accepted));
        assertTrue(participants.joined(lease, 1200));
        var foreign = new ai.epic.villagers.api.VillagerEncounterJoin(UUID.randomUUID(), player, meeting, 11_200);
        when(service.joinStatus(holder, accepted.joinId(), player)).thenReturn(ApiResult.success(foreign));
        org.junit.jupiter.api.Assertions.assertFalse(participants.joined(lease, 0));
        participants.leave(lease);
        verify(service).leaveJoin(holder, accepted.joinId(), player);
    }

    @Test
    void encountersUnderWayAreProjectedWithTheTicksTheyHaveLeft() {
        when(service.current()).thenReturn(ApiResult.success(List.of(
                new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.HAND_OVER, 9_900, 10_070),
                new VillagerEncounter(new VillagerEncounterId(UUID.randomUUID()), "village", taker, giver,
                        VillagerEncounterCause.AT_FEATURE, 9_800, 9_990))));

        List<Encounter> current = encounters.current();

        assertEquals(new Encounter(id.value(), giver.actorId().value(), giver.identityId(), taker.actorId().value(),
                taker.identityId(), Cause.HAND_OVER, 70), current.getFirst());
        assertEquals(Cause.AT_FEATURE, current.get(1).cause());
        assertEquals(0, current.get(1).ticksLeft(), "one already due has no time left, not less than none");
    }

    @Test
    void aTradeIsReportedOnceItsBargainHasEndedWithHowItEnded() {
        VillagerEncounterParty buyer = new VillagerEncounterParty(ActorId.random(), UUID.randomUUID());
        VillagerEncounterParty seller = new VillagerEncounterParty(ActorId.random(), UUID.randomUUID());
        VillagerEncounter trade = new VillagerEncounter(new VillagerEncounterId(UUID.randomUUID()), "village", buyer,
                seller, VillagerEncounterCause.TRADE, 9_900, 10_070);
        VillagerEncounter passing = new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.PASSING,
                9_900, 10_050);

        when(service.current()).thenReturn(ApiResult.success(List.of(trade, passing)));
        assertEquals(List.of(id.value()), encounters.current().stream().map(Encounter::id).toList(),
                "undecided: nothing to put words to yet, and the meeting beside it is still reported");

        VillagerDeal agreed = deal(trade, buyer, seller, VillagerDealOutcome.AGREED, "agreed", 4);
        when(service.current()).thenReturn(ApiResult.success(List.of(trade.withDeal(agreed), passing)));
        assertEquals(1, encounters.current().size(), "agreed is not struck: Core is still moving the goods");

        when(service.current()).thenReturn(ApiResult.success(List.of(
                trade.withDeal(agreed.ended(VillagerDealOutcome.FAILED, "exchange_timed_out", 10_010)), passing)));
        assertEquals(1, encounters.current().size(), "a sale that did not happen is given no words");

        when(service.current()).thenReturn(ApiResult.success(List.of(
                trade.withDeal(agreed.ended(VillagerDealOutcome.STRUCK, "struck", 10_010)), passing)));
        Encounter struck = encounters.current().getFirst();
        assertEquals(Cause.TRADE, struck.cause());
        assertEquals(Optional.of(new Deal(buyer.identityId(), seller.identityId(), new Goods("oak log", 2),
                Optional.of(new Goods("carrot", 4)), true, false, 3, 5, 2)), struck.deal());
        assertEquals(2, encounters.current().size());

        when(service.current()).thenReturn(ApiResult.success(List.of(
                trade.withDeal(deal(trade, buyer, seller, VillagerDealOutcome.NO_DEAL, "price_too_low", 2)),
                trade.withDeal(deal(trade, buyer, seller, VillagerDealOutcome.NO_DEAL, "nothing_to_pay", 2)),
                trade.withDeal(deal(trade, buyer, seller, VillagerDealOutcome.NO_DEAL, "nothing_to_pay", 0)))));
        List<Deal> refused = encounters.current().stream().map(met -> met.deal().orElseThrow()).toList();
        assertTrue(!refused.get(0).struck() && !refused.get(0).couldNotSpare(), "would not pay the price");
        assertTrue(!refused.get(1).struck() && refused.get(1).couldNotSpare(), "would have, and could not spare it");
        assertEquals(Optional.of(new Goods("carrot", 2)), refused.get(1).payment());
        assertEquals(Optional.empty(), refused.get(2).payment(), "nothing the seller would take");
    }

    /** A bargain over two oak logs for carrots, the seller's floor three and the buyer's ceiling five. */
    private static VillagerDeal deal(VillagerEncounter trade, VillagerEncounterParty buyer, VillagerEncounterParty seller,
                                     VillagerDealOutcome outcome, String code, int carrots) {
        return new VillagerDeal(VillagerDealId.random(), "village", trade.encounterId(), seller, buyer,
                List.of(new ExchangeLine(new ItemKey("minecraft:oak_log"), 2)),
                carrots > 0 ? List.of(new ExchangeLine(new ItemKey("minecraft:carrot"), carrots)) : List.of(), outcome, code,
                2, 3, 5, 10_000, outcome.isFinal() ? Optional.of(10_005L) : Optional.empty());
    }

    @Test
    void anExtensionAsksOnlyForTheTimeStillMissingAndReportsWhatWasGranted() {
        VillagerEncounter running = new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.PASSING,
                9_900, 10_070);
        when(service.get(id)).thenReturn(ApiResult.success(running));
        when(service.extend(VillagerEncounterService.HOLDER, id, 330)).thenReturn(ApiResult.success(
                new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.PASSING, 9_900, 10_300)));

        assertEquals(OptionalInt.of(300), encounters.extend(id.value(), 400), "Villagers capped it and that is what is left");
        verify(service).extend(VillagerEncounterService.HOLDER, id, 330);

        assertEquals(OptionalInt.of(70), encounters.extend(id.value(), 60), "it already lasts long enough");
        verify(service, never()).extend(any(), any(), org.mockito.ArgumentMatchers.eq(60));
    }

    @Test
    void anEndedEncounterARefusalAndABadRequestGrantNothing() {
        when(service.get(id)).thenReturn(ApiResult.failure(ApiOutcome.NOT_FOUND, "encounter_not_found", "Ended."));
        assertEquals(OptionalInt.empty(), encounters.extend(id.value(), 400));

        when(service.get(id)).thenReturn(ApiResult.success(
                new VillagerEncounter(id, "village", giver, taker, VillagerEncounterCause.PASSING, 9_900, 10_070)));
        when(service.extend(any(), any(), anyInt())).thenReturn(
                ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "No."));
        assertEquals(OptionalInt.empty(), encounters.extend(id.value(), 400));
        assertEquals(OptionalInt.empty(), encounters.extend(id.value(), 0));

        when(service.current()).thenReturn(
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "Later."));
        assertTrue(encounters.current().isEmpty());
        when(service.current()).thenThrow(new IllegalStateException("private provider detail"));
        assertTrue(encounters.current().isEmpty());
    }

    @Test
    void nothingReachesVillagersOffTheServerThreadOrOnceItIsLost() {
        main.set(false);
        assertTrue(encounters.current().isEmpty());
        assertEquals(OptionalInt.empty(), encounters.extend(id.value(), 400));
        main.set(true);
        available.set(false);
        assertTrue(encounters.current().isEmpty());
        assertEquals(OptionalInt.empty(), encounters.extend(id.value(), 400));

        verifyNoInteractions(service);
    }
}
