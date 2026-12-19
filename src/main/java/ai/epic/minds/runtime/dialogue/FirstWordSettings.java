package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates whether residents speak first to players, and how often ({@link FirstWords}).
 *
 * <p>Parsed once on enable from {@code dialogue.speaks-first} and
 * {@code dialogue.speaks-first-per-hour}; defaults, ranges and what each does are documented beside
 * the keys in {@code src/main/resources/config.yml}. A first word is a request no player's line asks
 * for, so it is off unless an operator switches it on.
 *
 * @param enabled whether a resident may speak first at all (default false)
 * @param perHour the most first words on the whole server in any sixty minutes, 1..240 (default 30)
 */
public record FirstWordSettings(boolean enabled, int perHour) {
    /** First words switched off. */
    public static final FirstWordSettings OFF = new FirstWordSettings(false, 30);

    public FirstWordSettings {
        if (perHour < 1 || perHour > 240) {
            throw new IllegalArgumentException("dialogue.speaks-first-per-hour must be 1..240.");
        }
    }

    public static FirstWordSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object enabled = config.get("dialogue.speaks-first", false);
        Object perHour = config.get("dialogue.speaks-first-per-hour", 30);
        if (!(enabled instanceof Boolean flag)) {
            throw new IllegalArgumentException("dialogue.speaks-first must be boolean.");
        }
        if (!(perHour instanceof Integer) && !(perHour instanceof Long)) {
            throw new IllegalArgumentException("dialogue.speaks-first-per-hour must be an integer.");
        }
        long hourly = ((Number) perHour).longValue();
        if (hourly < 1 || hourly > 240) {
            throw new IllegalArgumentException("dialogue.speaks-first-per-hour must be 1..240.");
        }
        return new FirstWordSettings(flag, (int) hourly);
    }
}
