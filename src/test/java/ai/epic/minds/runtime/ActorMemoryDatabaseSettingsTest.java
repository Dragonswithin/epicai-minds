package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/** Offline parsing checks for existing PostgreSQL configuration; no database is contacted. */
class ActorMemoryDatabaseSettingsTest {
    @Test
    void retainsEstablishedConnectionKeysWithoutResetBehavior() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("database.jdbc-url", "jdbc:postgresql://127.0.0.1:5432/epicai_minds");
        config.set("database.username", "epicai_minds");
        config.set("database.password", "test-only-value");
        config.set("database.reset-mode", "rebuild_schema");
        ActorMemoryDatabaseSettings settings = ActorMemoryDatabaseSettings.from(config);
        assertEquals("test-only-value", settings.password());
        assertFalse(settings.toString().contains(settings.password()));
    }

    @Test
    void missingTargetCannotBecomeVolatileFallback() {
        assertThrows(IllegalArgumentException.class,
                () -> ActorMemoryDatabaseSettings.from(new MemoryConfiguration()));
        for (String url : new String[] {"jdbc:h2:mem:wrong", "jdbc:postgresql://host/",
                "jdbc:postgresql://name:secret@host/db", "jdbc:postgresql://host/db#fragment",
                "jdbc:postgresql://host/db?socketTimeout=0", "jdbc:postgresql://host/db/other",
                "jdbc:postgresql://host:0/db", "jdbc:postgresql://host:65536/db"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new ActorMemoryDatabaseSettings(url, "user", ""));
        }
    }
}
