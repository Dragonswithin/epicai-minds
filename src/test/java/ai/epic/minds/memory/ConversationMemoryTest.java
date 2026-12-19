package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks the bounds of one conversation memory: one plain line with a topic from the fixed list,
 * each of which a durable memory accepts. The wire form is {@link ConversationRecollectionTest}'s
 * subject. Pure values only; no model, storage or clock takes part.
 */
final class ConversationMemoryTest {
    @Test
    void aMemoryIsOneBoundedPlainLineWithATopicFromTheFixedList() {
        ConversationMemory memory = new ConversationMemory("  Sam told me he maps the coast.  ", "travel", true);

        assertEquals("Sam told me he maps the coast.", memory.text());
        assertTrue(memory.confidential());
        assertEquals(240, new ConversationMemory("x".repeat(240), "other", false).text().length());
        for (String text : List.of("", "  ", "x".repeat(241), "two\nlines", "bad break")) {
            assertThrows(IllegalArgumentException.class, () -> new ConversationMemory(text, "other", false));
        }
        assertThrows(IllegalArgumentException.class, () -> new ConversationMemory("Fine.", "gossip", false));
        assertThrows(NullPointerException.class, () -> new ConversationMemory(null, "other", false));
    }

    @Test
    void everyTopicAndTheLongestTextFitADurableMemory() {
        for (String topic : ConversationMemory.TOPICS) {
            new ActorMemoryEntry(UUID.randomUUID(), UUID.randomUUID(), new ActorMemorySource(UUID.randomUUID(),
                    ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, Instant.EPOCH),
                    "x".repeat(ConversationMemory.MAX_TEXT_CHARACTERS), Instant.EPOCH, Optional.of(UUID.randomUUID()),
                    Optional.of(topic), false, java.util.Optional.empty());
        }
        assertTrue(ConversationMemory.TOPICS.contains(ConversationMemory.PERSONAL));
    }
}
