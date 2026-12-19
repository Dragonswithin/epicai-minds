package ai.epic.minds.runtime.ingest;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates the {@code ingestion} configuration section for {@link CoreEventIngestion}.
 *
 * <p>Parsed once on enable without world, database or Core access. Defaults, ranges and units
 * are documented beside the keys in {@code src/main/resources/config.yml}.
 *
 * @param enabled whether Core events are turned into character memories (default false)
 * @param pollIntervalTicks server ticks between journal reads, 20..1200 (default 40)
 * @param maxEventsPerPoll journal events read per poll, 1..1024 (default 256)
 * @param maxMemoriesPerPoll memory writes admitted per poll, 1..64 (default 8)
 */
public record EventIngestionSettings(boolean enabled, int pollIntervalTicks, int maxEventsPerPoll, int maxMemoriesPerPoll) {
    public EventIngestionSettings {
        if (pollIntervalTicks < 20 || pollIntervalTicks > 1200 || maxEventsPerPoll < 1 || maxEventsPerPoll > 1024
                || maxMemoriesPerPoll < 1 || maxMemoriesPerPoll > 64) {
            throw new IllegalArgumentException("Invalid event ingestion poll or batch limits.");
        }
    }

    public static EventIngestionSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object enabled = config.get("ingestion.enabled", false);
        if (!(enabled instanceof Boolean flag)) {
            throw new IllegalArgumentException("ingestion.enabled must be boolean.");
        }
        return new EventIngestionSettings(flag, integer(config, "poll-interval-ticks", 40),
                integer(config, "max-events-per-poll", 256), integer(config, "max-memories-per-poll", 8));
    }

    private static int integer(ConfigurationSection config, String key, int fallback) {
        Object value = config.get("ingestion." + key, fallback);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException("ingestion." + key + " must be an integer.");
        }
        long number = ((Number) value).longValue();
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("ingestion." + key + " is outside the integer range.");
        }
        return (int) number;
    }
}
