package ai.epic.minds.runtime.dialogue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Objects;
import java.util.Optional;

/**
 * A resident's passing mood: the colour that what is happening to its body just now gives its
 * talk.
 *
 * <p>The mood is read afresh at every turn from the body's own observations, the block
 * {@link ObservedBodyContext} builds, and is never stored: it passes when its cause does.
 * {@link PlayerDialogueGrounding} puts it in the turn's context so the character answers a
 * little shorter when hungry or a little warily at night, where the bare readings alone tend to
 * be reported rather than felt. Only one mood is given, the most pressing: fresh hurt or danger
 * to the body, then an enemy in sight, old hurts, hunger, cold, rain, and being out after dark.
 * An ordinary moment has no mood, and none is invented: a section the body could not read counts
 * for nothing. A mood colours tone only. It is not a fact for the character to recite, and it
 * never changes what the character knows or may do. What happened a while ago, a blow last night
 * or a good sale this morning, is {@link LingeringMood}'s, which stands in only when this gives
 * none. Pure; reads nothing.
 */
public final class Mood {
    /** Seconds after being hurt for which the fright of it lasts. */
    static final int FRESH_HURT_SECONDS = 30;
    /** Food level, of twenty, at or below which a resident is hungry enough to show it. */
    static final int HUNGRY_FOOD_LEVEL = 6;

    private Mood() {
    }

    /**
     * The mood the body's present state gives, in words that follow "You are".
     *
     * @param observedNow the body's observations for this turn; an empty object when nothing was captured
     * @return the most pressing mood, or empty for an ordinary moment
     */
    public static Optional<String> of(JsonObject observedNow) {
        Objects.requireNonNull(observedNow, "observedNow");
        JsonObject condition = section(observedNow, "condition");
        JsonObject environment = section(observedNow, "environment");
        if (flag(condition, "on_fire") || flag(condition, "short_of_air")
                || number(section(condition, "recent_damage"), "seconds_ago", Integer.MAX_VALUE) <= FRESH_HURT_SECONDS) {
            return Optional.of("frightened and hurting, with little patience for talk");
        }
        JsonElement sees = observedNow.get("sees");
        if (sees != null && sees.isJsonArray()) {
            for (JsonElement seen : sees.getAsJsonArray()) {
                if (seen.isJsonObject() && flag(seen.getAsJsonObject(), "hostile")) {
                    return Optional.of("on edge, with danger in sight");
                }
            }
        }
        double health = number(condition, "health", -1);
        double full = number(condition, "max_health", -1);
        if (health >= 0 && full > 0 && health < full / 2) {
            return Optional.of("sore and weary from your hurts");
        }
        double food = number(section(observedNow, "hunger"), "food_level", -1);
        if (food >= 0 && food <= HUNGRY_FOOD_LEVEL) {
            return Optional.of("hungry and short-tempered for it");
        }
        if (flag(condition, "freezing")) {
            return Optional.of("chilled to the bone");
        }
        if (flag(environment, "rain_falling_on_me")) {
            return Optional.of("damp and a little out of sorts");
        }
        JsonElement time = environment.get("time_of_day");
        if (time != null && time.isJsonPrimitive() && time.getAsString().equals("night")
                && flag(environment, "open_sky_above")) {
            return Optional.of("uneasy to be out of doors after dark");
        }
        return Optional.empty();
    }

    /** The named section, or an empty object when it is absent or was not read. */
    private static JsonObject section(JsonObject parent, String name) {
        JsonElement section = parent.get(name);
        return section != null && section.isJsonObject() ? section.getAsJsonObject() : new JsonObject();
    }

    private static boolean flag(JsonObject section, String name) {
        JsonElement value = section.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }

    private static double number(JsonObject section, String name, double fallback) {
        JsonElement value = section.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                ? value.getAsDouble() : fallback;
    }
}
