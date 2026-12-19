package ai.epic.minds.runtime.village;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates {@code village-talk}: whether residents talk with each other, and how often.
 *
 * <p>Such a talk is a model request no player asked for, so it is off unless an operator turns
 * it on, and bounded when on: at most {@code max-per-hour} talks for the whole server, and the
 * same two residents no sooner than {@code pair-rest-minutes} after their last. {@link VillageTalk}
 * adds bounds that are not settings: one talk at a time, and only while a player holding the talk
 * permission is within hearing. Parsed once on enable, without world, database or model access;
 * defaults and effects are documented at {@code src/main/resources/config.yml}.
 *
 * @param enabled whether residents talk with each other at all
 * @param maxPerHour most talks started in any sixty minutes, 1..240
 * @param pairRestMinutes minutes before the same two residents talk again, 1..1440
 */
public record VillageTalkSettings(boolean enabled, int maxPerHour, int pairRestMinutes) {
    /** Talks an hour and minutes of rest when the configuration names neither. */
    public static final int DEFAULT_MAX_PER_HOUR = 20;
    public static final int DEFAULT_PAIR_REST_MINUTES = 30;

    public VillageTalkSettings {
        if (maxPerHour < 1 || maxPerHour > 240 || pairRestMinutes < 1 || pairRestMinutes > 1440) {
            throw new IllegalArgumentException(
                    "village-talk.max-per-hour must be 1..240 and pair-rest-minutes 1..1440.");
        }
    }

    public static VillageTalkSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object enabled = config.get("village-talk.enabled", false);
        Object perHour = config.get("village-talk.max-per-hour", DEFAULT_MAX_PER_HOUR);
        Object rest = config.get("village-talk.pair-rest-minutes", DEFAULT_PAIR_REST_MINUTES);
        if (!(enabled instanceof Boolean flag) || !(perHour instanceof Integer hourly) || !(rest instanceof Integer minutes)) {
            throw new IllegalArgumentException("village-talk.enabled must be true or false, and max-per-hour and "
                    + "pair-rest-minutes whole numbers.");
        }
        return new VillageTalkSettings(flag, hourly, minutes);
    }
}
