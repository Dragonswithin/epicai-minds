package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/** Offline configuration contract tests; no Paper server, provider or storage is started. */
class ActorMindSettingsTest {
    @Test
    void absentSettingsUseBoundedResourceDefaults() {
        assertEquals(new ActorMindSettings(1000, 32, 32, 128), ActorMindSettings.from(new MemoryConfiguration()));
    }

    @Test
    void providerSettingsAreOutsideResourceParsing() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("ollama.base-url", "http://127.0.0.1:4000/v1");
        assertEquals(new ActorMindSettings(1000, 32, 32, 128), ActorMindSettings.from(config));
        config.set("inference.mode", "openai-compatible");
        assertEquals(new ActorMindSettings(1000, 32, 32, 128), ActorMindSettings.from(config));
    }

    @Test
    void malformedAndUnboundedLimitsAreRejected() {
        for (Object value : new Object[] {"32", 3.2, false, 0, 129, Long.MAX_VALUE}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set("memory.entries-per-actor", value);
            assertThrows(IllegalArgumentException.class, () -> ActorMindSettings.from(config));
        }
        assertThrows(IllegalArgumentException.class, () -> new ActorMindSettings(10_001, 32, 32, 128));
        assertThrows(IllegalArgumentException.class, () -> new ActorMindSettings(1, 32, 129, 128));
        assertThrows(IllegalArgumentException.class, () -> new ActorMindSettings(1, 32, 32, 0));
    }
}
