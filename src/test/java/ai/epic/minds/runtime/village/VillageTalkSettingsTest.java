package ai.epic.minds.runtime.village;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that talks between residents are off unless switched on, and that their bounds
 * keep their ranges and types. Uses only Paper's in-memory configuration container.
 */
final class VillageTalkSettingsTest {
    @Test
    void residentsDoNotTalkWithEachOtherUnlessSwitchedOnAndTheBoundsHaveDefaults() {
        VillageTalkSettings absent = VillageTalkSettings.from(new MemoryConfiguration());

        assertFalse(absent.enabled());
        assertEquals(new VillageTalkSettings(false, 20, 30), absent);

        MemoryConfiguration config = new MemoryConfiguration();
        config.set("village-talk.enabled", true);
        config.set("village-talk.max-per-hour", 6);
        config.set("village-talk.pair-rest-minutes", 120);
        assertEquals(new VillageTalkSettings(true, 6, 120), VillageTalkSettings.from(config));
    }

    @Test
    void boundsOutsideTheirRangesAndValuesOfTheWrongTypeAreRefused() {
        assertEquals(240, new VillageTalkSettings(true, 240, 1440).maxPerHour());
        for (int[] bad : new int[][] {{0, 30}, {241, 30}, {20, 0}, {20, 1441}}) {
            assertThrows(IllegalArgumentException.class, () -> new VillageTalkSettings(true, bad[0], bad[1]));
        }
        for (Object[] wrong : new Object[][] {{"village-talk.enabled", "yes"}, {"village-talk.max-per-hour", "20"},
                {"village-talk.pair-rest-minutes", 30.5}}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set((String) wrong[0], wrong[1]);
            assertThrows(IllegalArgumentException.class, () -> VillageTalkSettings.from(config), (String) wrong[0]);
        }
    }
}
