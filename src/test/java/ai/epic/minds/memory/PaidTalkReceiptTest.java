package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class PaidTalkReceiptTest {
    @Test void existingReceiptIdentityFormulaIsUnchangedByMovingThePolicyToItsMemoryOwner() {
        UUID character = UUID.fromString("00000000-0000-4000-8000-000000000001");
        UUID buyer = UUID.fromString("00000000-0000-4000-8000-000000000002");
        UUID about = UUID.fromString("00000000-0000-4000-8000-000000000003");
        Instant at = Instant.parse("2026-11-17T20:00:00Z");
        assertEquals(UUID.fromString("fb907e8e-138c-3a6d-94c1-6f005cd4fbe0"),
                PaidTalkReceipt.source(character, buyer, about, at).sourceId());
        var receipt = PaidTalkReceipt.entry(UUID.randomUUID(), character, buyer, about, "Rowan", at);
        assertTrue(PaidTalkReceipt.isAbout(receipt, about));
        assertFalse(PaidTalkReceipt.isAbout(receipt, UUID.randomUUID()));
        assertEquals("Rowan", receipt.summary());
        assertFalse(receipt.summary().contains(about.toString()));
        assertEquals(buyer, receipt.counterpart().orElseThrow());
    }
}
