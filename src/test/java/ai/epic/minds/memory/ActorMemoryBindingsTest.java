package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Pure lease tests proving actor-slot reuse cannot revive a predecessor character binding. */
final class ActorMemoryBindingsTest {
    @Test
    void transferringCharacterToAnotherActorInvalidatesOriginalAndReusesCapacity() {
        ActorMemoryBindings bindings = new ActorMemoryBindings(1);
        UUID character = UUID.randomUUID();
        var original = bindings.bind(UUID.randomUUID(), character);

        var transferred = bindings.bind(UUID.randomUUID(), character);

        assertFalse(bindings.isCurrent(original));
        assertTrue(bindings.isCurrent(transferred));
        assertEquals(1, bindings.actorCount());
        assertFalse(bindings.unbind(original));
        assertTrue(bindings.isCurrent(transferred));
    }

    @Test
    void actorSlotReplacementAndRebindingNeverReviveOldTokens() {
        ActorMemoryBindings bindings = new ActorMemoryBindings(1);
        UUID actor = UUID.randomUUID();
        UUID originalCharacter = UUID.randomUUID();
        var original = bindings.bind(actor, originalCharacter);
        var replacement = bindings.bind(actor, UUID.randomUUID());
        var rebound = bindings.bind(actor, originalCharacter);

        assertFalse(bindings.isCurrent(original));
        assertFalse(bindings.isCurrent(replacement));
        assertTrue(bindings.isCurrent(rebound));
        assertFalse(bindings.unbind(original));
    }

    @Test
    void exhaustedCapacityRejectsNewCharacterWithoutEvictingExistingLease() {
        ActorMemoryBindings bindings = new ActorMemoryBindings(1);
        var existing = bindings.bind(UUID.randomUUID(), UUID.randomUUID());

        assertThrows(IllegalStateException.class,
                () -> bindings.bind(UUID.randomUUID(), UUID.randomUUID()));
        assertTrue(bindings.isCurrent(existing));
        assertTrue(bindings.unbind(existing));
        assertEquals(0, bindings.actorCount());
        bindings.bind(UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    void closeInvalidatesAllTokensWithoutAnyRepository() {
        ActorMemoryBindings bindings = new ActorMemoryBindings(1);
        var existing = bindings.bind(UUID.randomUUID(), UUID.randomUUID());

        bindings.close();
        bindings.close();

        assertFalse(bindings.isCurrent(existing));
        assertEquals(0, bindings.actorCount());
        assertThrows(IllegalStateException.class,
                () -> bindings.bind(existing.actorId(), existing.memoryIdentity()));
    }
}
