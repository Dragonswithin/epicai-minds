package ai.epic.minds.runtime;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates active binding, durable-memory retention, and asynchronous admission bounds.
 *
 * <p>{@link LanguageModelSettings} owns provider configuration. Legacy endpoint/model settings
 * are not consumed; parsing never starts a provider or accesses persistent memory. The plugin reads this on
 * enable and owns the resulting immutable settings for that lifecycle. Resource comments in
 * {@code src/main/resources/config.yml} define the same defaults, ranges and units.
 */
public record ActorMindSettings(
        int maxActors, int entriesPerActor, int maxPendingRequests, int maxPendingMemoryOperations) {
    public ActorMindSettings {
        requireRange(maxActors, 1, 10_000, "memory.max-actors");
        requireRange(entriesPerActor, 1, 128, "memory.entries-per-actor");
        requireRange(maxPendingRequests, 1, 128, "inference.max-pending-requests");
        requireRange(maxPendingMemoryOperations, 1, 1024, "memory.max-pending-operations");
    }

    /** Rejects malformed resource limits; provider selection is validated separately. */
    public static ActorMindSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        return new ActorMindSettings(
                integer(config, "memory.max-actors", 1000),
                integer(config, "memory.entries-per-actor", 32),
                integer(config, "inference.max-pending-requests", 32),
                integer(config, "memory.max-pending-operations", 128));
    }

    private static int integer(ConfigurationSection config, String path, int fallback) {
        Object value = config.get(path, fallback);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException(path + " must be an integer.");
        }
        long numeric = ((Number) value).longValue();
        if (numeric < Integer.MIN_VALUE || numeric > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(path + " is outside the integer range.");
        }
        return (int) numeric;
    }

    private static void requireRange(int value, int min, int max, String path) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(path + " must be between " + min + " and " + max + ".");
        }
    }
}
