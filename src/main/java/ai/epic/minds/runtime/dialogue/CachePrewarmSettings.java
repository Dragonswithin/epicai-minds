package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates whether a player's opening of a talk warms the model's prompt cache, and how often
 * ({@link CachePrewarm}).
 *
 * <p>Parsed once on enable from {@code dialogue.prewarm-cache} and {@code dialogue.prewarm-per-hour};
 * defaults, ranges and what each does are documented beside the keys in
 * {@code src/main/resources/config.yml}. A pre-warm is a request no player's line asks for, so it is
 * off unless an operator switches it on. Whether it can run at all also needs the local provider, or Claude with
 * {@code inference.claude.prompt-caching}, which the plugin checks when it installs dialogue.
 *
 * @param enabled whether opening a talk may warm the cache (default false)
 * @param perHour the most pre-warms on the whole server in any sixty minutes, 1..600 (default 60)
 */
public record CachePrewarmSettings(boolean enabled, int perHour) {
    /** Pre-warming switched off. */
    public static final CachePrewarmSettings OFF = new CachePrewarmSettings(false, 60);

    public CachePrewarmSettings {
        if (perHour < 1 || perHour > 600) {
            throw new IllegalArgumentException("dialogue.prewarm-per-hour must be 1..600.");
        }
    }

    public static CachePrewarmSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object enabled = config.get("dialogue.prewarm-cache", false);
        Object perHour = config.get("dialogue.prewarm-per-hour", 60);
        if (!(enabled instanceof Boolean flag)) {
            throw new IllegalArgumentException("dialogue.prewarm-cache must be boolean.");
        }
        if (!(perHour instanceof Integer) && !(perHour instanceof Long)) {
            throw new IllegalArgumentException("dialogue.prewarm-per-hour must be an integer.");
        }
        long hourly = ((Number) perHour).longValue();
        if (hourly < 1 || hourly > 600) {
            throw new IllegalArgumentException("dialogue.prewarm-per-hour must be 1..600.");
        }
        return new CachePrewarmSettings(flag, (int) hourly);
    }
}
