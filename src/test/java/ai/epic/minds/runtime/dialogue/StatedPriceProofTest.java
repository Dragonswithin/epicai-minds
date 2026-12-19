package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Offer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Terms;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class StatedPriceProofTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID buyer = UUID.randomUUID();
    private final ResidentActionPort port = mock(ResidentActionPort.class);
    private final Prices books = new Prices("minecraft:emerald", 0,
            List.of(new Terms("minecraft:book", 15, 3, 20)), List.of());

    @Test
    void currentOwnerPriceIsTheCorrectionAndOnlyReadMethodsRun() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of(Kind.SELL_FROM_STORE))));
        when(port.storePrices(actor, buyer)).thenReturn(Optional.of(books));
        List<String> lines = proof().inspect(actor, buyer, "minecraft:book", false);
        assertTrue(lines.getFirst().contains("PASS_mended"), lines.toString());
        assertTrue(lines.get(1).contains("stated=4 owner_price=3 corrections=1"));
        assertTrue(lines.get(2).contains("candidate_not_published=true model_calls=0 requests=0"));
        assertEquals(3, books.sells().getFirst().currency());
        verify(port).offer(actor, buyer);
        verify(port).storePrices(actor, buyer);
        verifyNoMoreInteractions(port);
    }

    @Test
    void ownerVetoStopsBeforeAnyPricesRead() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of())));
        assertTrue(proof().inspect(actor, buyer, "minecraft:book", false).getFirst().contains("store_not_offered"));
        verify(port).offer(actor, buyer);
        verifyNoMoreInteractions(port);
    }

    @Test
    void ownTradeAmbiguityIsNotRemovedToForceAProof() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of(Kind.SELL_FROM_STORE, Kind.TRADE))));
        when(port.storePrices(actor, buyer)).thenReturn(Optional.of(books));
        when(port.prices(actor, buyer)).thenReturn(Optional.of(books));
        assertTrue(proof().inspect(actor, buyer, "minecraft:book", false).getFirst().contains("ambiguous_or_unchecked"));
    }

    @Test
    void absentTermAndFailedReadsNeverBecomeAPassOrExposeFailureWords() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of(Kind.SELL_FROM_STORE))));
        when(port.storePrices(actor, buyer)).thenReturn(Optional.empty());
        assertTrue(proof().inspect(actor, buyer, "minecraft:book", false).getFirst().contains("no_current_term"));
        when(port.storePrices(actor, buyer)).thenThrow(new IllegalStateException("private failure detail"));
        String failed = proof().inspect(actor, buyer, "minecraft:book", false).toString();
        assertTrue(failed.contains("read_failed"));
        assertFalse(failed.contains("private"));
    }

    @Test
    void malformedInputNeverResolvesAService() {
        AtomicInteger reads = new AtomicInteger();
        StatedPriceProof probe = new StatedPriceProof(() -> { reads.incrementAndGet(); return Optional.of(port); });
        assertTrue(probe.inspect(actor, buyer, "not a key", false).getFirst().contains("invalid_item"));
        assertEquals(0, reads.get());
    }

    @Test
    void missingActionsCannotSupplyASyntheticPrice() {
        assertTrue(new StatedPriceProof(Optional::empty).inspect(actor, buyer, "minecraft:book", false)
                .getFirst().contains("actions_unavailable"));
    }

    @Test
    void eachModeChecksTheOwnerUnitWithoutPublishingOrSubmittingAnything() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of(Kind.SELL_FROM_STORE, Kind.TRADE))));
        when(port.storePrices(actor, buyer)).thenReturn(Optional.of(books));
        when(port.prices(actor, buyer)).thenReturn(Optional.of(books));
        List<String> lines = proof().inspect(actor, buyer, "minecraft:book", true);
        assertTrue(lines.getFirst().contains("PASS_mended kind=store_unit"), lines.toString());
        assertTrue(lines.get(1).contains("unit_items=15 stated=3 owner_price=3 corrections=1 unit_mode=each"));
        verify(port).offer(actor, buyer);
        verify(port).storePrices(actor, buyer);
        verify(port).prices(actor, buyer);
        verifyNoMoreInteractions(port);
    }

    @Test
    void eachModeCannotClaimAUnitCorrectionForSingleItemTerms() {
        when(port.offer(actor, buyer)).thenReturn(Optional.of(offer(Set.of(Kind.SELL_FROM_STORE))));
        when(port.storePrices(actor, buyer)).thenReturn(Optional.of(new Prices("minecraft:emerald", 0,
                List.of(new Terms("minecraft:book", 1, 2, 4)), List.of())));
        assertTrue(proof().inspect(actor, buyer, "minecraft:book", true).getFirst().contains("single_item_unit"));
    }

    private StatedPriceProof proof() {
        return new StatedPriceProof(() -> Optional.of(port));
    }

    private static Offer offer(Set<Kind> available) {
        return new Offer(available, Map.of(), List.of(), Optional.empty());
    }
}
