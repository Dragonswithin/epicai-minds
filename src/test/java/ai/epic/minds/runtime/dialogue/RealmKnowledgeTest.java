package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class RealmKnowledgeTest {
    @Test
    void currentNetherAndEndAreFirsthandWithoutInventingVisitHistoryOrLocalRoutes() {
        String nether = RealmKnowledge.current("minecraft:the_nether").orElseThrow();
        assertTrue(nether.contains("in the Nether now"));
        assertTrue(nether.contains("firsthand"));
        assertTrue(nether.contains("nothing about earlier visits"));
        assertTrue(nether.contains("portals or a way home"));
        assertTrue(RealmKnowledge.current("minecraft:the_end").orElseThrow().contains("in the End now"));
        assertFalse(ResidentRolePrompt.WORLD.contains("You have seen neither"));
    }

    @Test
    void onlyKnownCurrentRealmsGrantThisKnowledgeAndNoInternalKeyIsPublished() {
        String overworld = RealmKnowledge.current("minecraft:overworld").orElseThrow();
        assertTrue(overworld.contains("in the Overworld now"));
        assertFalse(overworld.contains("minecraft:"));
        assertTrue(RealmKnowledge.current("epicai:flat").isEmpty());
        assertTrue(RealmKnowledge.current("minecraft:unknown").isEmpty());
        assertTrue(RealmKnowledge.current("someone:the_nether").isEmpty());
    }
}
