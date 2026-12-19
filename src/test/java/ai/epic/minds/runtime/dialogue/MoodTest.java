package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Checks the one mood a body's present state gives: each cause, which is the more pressing when
 * two hold, and that an ordinary moment or an unread section gives none. Hand-written observation
 * blocks in the shape {@link ObservedBodyContext} produces; no Core read, model or clock.
 */
final class MoodTest {
    @Test
    void anOrdinaryMomentHasNoMoodAndAnUnreadSectionCountsForNothing() {
        assertEquals(Optional.empty(), Mood.of(body("")));
        assertEquals(Optional.empty(), Mood.of(new JsonObject()));
        assertEquals(Optional.empty(), Mood.of(JsonParser.parseString("""
                {"condition":{"unknown":"physical_unavailable"},"hunger":{"unknown":"hunger_unavailable"},
                "environment":{"unknown":"environment_unavailable"},"sees":{"unknown":"scene_unavailable"}}
                """).getAsJsonObject()));
        assertEquals(Optional.empty(), Mood.of(body("\"environment\":{\"time_of_day\":\"night\",\"open_sky_above\":false}")),
                "indoors at night is where a villager should be");
    }

    @Test
    void eachCauseGivesItsOwnMood() {
        assertEquals("frightened and hurting, with little patience for talk",
                mood("\"condition\":{\"health\":18.0,\"max_health\":20.0,\"on_fire\":true}"));
        assertEquals("frightened and hurting, with little patience for talk",
                mood("\"condition\":{\"health\":18.0,\"max_health\":20.0,\"recent_damage\":{\"cause\":\"mob attack\",\"seconds_ago\":30}}"));
        assertEquals("on edge, with danger in sight",
                mood("\"sees\":[{\"what\":\"cow\"},{\"what\":\"zombie\",\"hostile\":true,\"distance_blocks\":9.0}]"));
        assertEquals("sore and weary from your hurts", mood("\"condition\":{\"health\":9.5,\"max_health\":20.0}"));
        assertEquals("hungry and short-tempered for it", mood("\"hunger\":{\"food_level\":6,\"max_food_level\":20}"));
        assertEquals("chilled to the bone", mood("\"condition\":{\"health\":20.0,\"max_health\":20.0,\"freezing\":true}"));
        assertEquals("damp and a little out of sorts", mood("\"environment\":{\"time_of_day\":\"morning\",\"rain_falling_on_me\":true}"));
        assertEquals("uneasy to be out of doors after dark",
                mood("\"environment\":{\"time_of_day\":\"night\",\"open_sky_above\":true}"));
    }

    @Test
    void theMorePressingCauseWinsAndBoundsAreExact() {
        assertEquals("on edge, with danger in sight", mood("\"hunger\":{\"food_level\":2},"
                + "\"sees\":[{\"what\":\"skeleton\",\"hostile\":true}],"
                + "\"environment\":{\"time_of_day\":\"night\",\"open_sky_above\":true,\"rain_falling_on_me\":true}"));
        assertEquals("hungry and short-tempered for it", mood("\"hunger\":{\"food_level\":3},"
                + "\"environment\":{\"time_of_day\":\"night\",\"open_sky_above\":true,\"rain_falling_on_me\":true}"));
        assertEquals(Optional.empty(), Mood.of(body("\"hunger\":{\"food_level\":7}")));
        assertEquals(Optional.empty(), Mood.of(body("\"condition\":{\"health\":10.0,\"max_health\":20.0}")),
                "half its health is not yet less than half");
        assertEquals(Optional.empty(), Mood.of(body(
                "\"condition\":{\"health\":20.0,\"max_health\":20.0,\"recent_damage\":{\"cause\":\"fall\",\"seconds_ago\":31}}")),
                "the fright of a hurt passes");
        assertTrue(Mood.of(body("\"sees\":[{\"what\":\"player\",\"name\":\"Sam\"}]")).isEmpty());
    }

    private static String mood(String sections) {
        return Mood.of(body(sections)).orElseThrow();
    }

    /** An observation block holding these sections and nothing else. */
    private static JsonObject body(String sections) {
        return JsonParser.parseString("{" + sections + "}").getAsJsonObject();
    }
}
