package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link ActorMemoryEntry#naming}: a line made from an event calls its player
 * {@link ActorMemoryEntry#UNNAMED_PLAYER}, and a reader puts other words in that one place. The
 * first such mention is replaced and only that one, a line's opening word keeps its capital,
 * everything else about the entry is kept, and an entry is returned untouched when there is
 * nothing to replace, nothing to put there, or no room for it. Pure values.
 */
final class ActorMemoryEntryTest {
    private static final UUID PLAYER = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");

    @Test
    void theUnnamedPlayerIsReplacedOnceAndTheRestIsKept() {
        ActorMemoryEntry attack = entry("A player attacked me.");
        ActorMemoryEntry named = attack.naming("Garrick");

        assertEquals("Garrick attacked me.", named.summary());
        assertEquals(attack.source(), named.source());
        assertEquals(attack.counterpart(), named.counterpart());
        assertEquals(attack.topic(), named.topic());
        assertEquals(attack.committedAt(), named.committedAt());
        assertEquals("A stranger attacked me.", attack.naming("a stranger").summary(), "the line's opening takes a capital");
        assertEquals("I gave a stranger 6 bread.", entry("I gave a player 6 bread.").naming("a stranger").summary());
        assertEquals("I gave Garrick 1 player head.", entry("I gave a player 1 player head.").naming(" Garrick ").summary(),
                "an item's own name is left alone");
        assertEquals("Garrick gave me a player.", entry("A player gave me a player.").naming("Garrick").summary(),
                "only the first mention is the player");
        assertEquals("They attacked me.", attack.naming("they", "them").summary(), "the one who did it opens the line");
        assertEquals("I gave them 6 bread.", entry("I gave a player 6 bread.").naming("they", "them").summary(),
                "later in the line it was done to them");
        assertSame(attack, attack.naming(" ", "them"), "blank words for the place it stands in name nobody");
    }

    @Test
    void anEntryWithNothingToNameIsReturnedAsItIs() {
        ActorMemoryEntry ownLife = entry("I had to run from a threat.");
        ActorMemoryEntry attack = entry("A player attacked me.");
        ActorMemoryEntry full = entry("I gave a player " + "x".repeat(ActorMemoryEntry.MAX_SUMMARY_CHARACTERS - 17) + ".");

        assertSame(ownLife, ownLife.naming("Garrick"));
        assertSame(attack, attack.naming("  "), "blank words name nobody");
        assertSame(full, full.naming("someone with a very long name"), "a line that would grow past its bound is kept");
        ActorMemoryEntry near = entry("A playerless hall stood empty.");
        assertSame(near, near.naming("Garrick"), "a longer word that only begins the same is not the player");
        assertThrows(NullPointerException.class, () -> attack.naming(null));
    }

    private static ActorMemoryEntry entry(String line) {
        return new ActorMemoryEntry(new UUID(1, 1), new UUID(2, 2), new ActorMemorySource(new UUID(3, line.hashCode()),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), line, NOON, Optional.of(PLAYER), Optional.of("danger"),
                false, java.util.Optional.empty());
    }
}
