package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for opt-in dialogue defaults, admission bounds and strict configuration types.
 * Uses only Paper's in-memory configuration value container: no server, model, database,
 * filesystem configuration, scheduler or network is started or modified.
 */
final class PlayerDialogueSettingsTest {
    @Test
    void absentConfigurationIsDisabledWithBoundedDefaults() {
        PlayerDialogueSettings settings = PlayerDialogueSettings.from(new MemoryConfiguration());

        assertFalse(settings.enabled());
        assertEquals(new PlayerDialogueSettings(false, 64, 16, 6), settings);
    }

    @Test
    void explicitBooleanIntegralLimitsAndFractionalDistanceAreAccepted() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("dialogue.enabled", true);
        config.set("dialogue.max-sessions", 12L);
        config.set("dialogue.max-pending-turns", 3);
        config.set("dialogue.max-distance-blocks", 4.5);

        assertEquals(new PlayerDialogueSettings(true, 12, 3, 4.5), PlayerDialogueSettings.from(config));
    }

    @Test
    void inclusiveLimitsAreAccepted() {
        assertEquals(2.0, new PlayerDialogueSettings(true, 1, 1, 2).maxDistance());
        assertEquals(16.0, new PlayerDialogueSettings(true, 256, 128, 16).maxDistance());
    }

    @Test
    void sessionAndPendingLimitsRejectOutOfRangeAndOversubscription() {
        for (int sessions : new int[]{Integer.MIN_VALUE, 0, 257, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new PlayerDialogueSettings(true, sessions, 1, 6));
        }
        for (int pending : new int[]{Integer.MIN_VALUE, 0, 129, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new PlayerDialogueSettings(true, 256, pending, 6));
        }
        assertThrows(IllegalArgumentException.class, () -> new PlayerDialogueSettings(true, 2, 3, 6));
    }

    @Test
    void aTalkRunsTenMinutesUnlessSetWithinOneToThirty() {
        assertEquals(10, PlayerDialogueSettings.from(new MemoryConfiguration()).maxTalkMinutes());
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("dialogue.max-talk-minutes", 30);
        assertEquals(30, PlayerDialogueSettings.from(config).maxTalkMinutes());
        for (int minutes : new int[]{0, 31}) {
            config.set("dialogue.max-talk-minutes", minutes);
            assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
        }
        config.set("dialogue.max-talk-minutes", "ten");
        assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
    }

    @Test
    void actionsAreOfferedUnlessSwitchedOff() {
        assertTrue(PlayerDialogueSettings.from(new MemoryConfiguration()).actionsEnabled());
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("dialogue.actions-enabled", false);
        assertFalse(PlayerDialogueSettings.from(config).actionsEnabled());
        config.set("dialogue.actions-enabled", "yes");
        assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
    }

    @Test
    void residentsGossipUnlessSwitchedOff() {
        assertTrue(PlayerDialogueSettings.from(new MemoryConfiguration()).gossipEnabled());
        assertTrue(new PlayerDialogueSettings(true, 8, 4, 6).gossipEnabled());
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("dialogue.gossip-enabled", false);
        assertFalse(PlayerDialogueSettings.from(config).gossipEnabled());
        assertTrue(PlayerDialogueSettings.from(config).actionsEnabled());
        config.set("dialogue.gossip-enabled", "no");
        assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
    }

    @Test
    void residentsAreToldOfTheMusicTheyCanHearUnlessSwitchedOff() {
        assertTrue(PlayerDialogueSettings.from(new MemoryConfiguration()).musicEnabled());
        assertTrue(new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300, true, true, 12.0, 4).musicEnabled());
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("dialogue.music-enabled", false);
        assertFalse(PlayerDialogueSettings.from(config).musicEnabled());
        assertTrue(PlayerDialogueSettings.from(config).gossipEnabled());
        config.set("dialogue.music-enabled", "off");
        assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
    }

    @Test
    void idleTimeoutDefaultsToFiveMinutesAndAcceptsItsRange() {
        assertEquals(300, PlayerDialogueSettings.from(new MemoryConfiguration()).idleTimeoutSeconds());
        for (int seconds : new int[]{30, 3600}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set("dialogue.idle-timeout-seconds", seconds);
            assertEquals(seconds, PlayerDialogueSettings.from(config).idleTimeoutSeconds());
        }
    }

    @Test
    void idleTimeoutRejectsOutOfRangeAndNonIntegerValues() {
        for (Object invalid : new Object[]{29, 3601, 0, -1, "300", 300.5, true}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set("dialogue.idle-timeout-seconds", invalid);
            assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
        }
    }

    @Test
    void distanceRejectsNonfiniteAndOutOfRangeValues() {
        for (double distance : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, 1.99, 16.01}) {
            assertThrows(IllegalArgumentException.class, () -> new PlayerDialogueSettings(true, 4, 2, distance));
        }
    }

    @Test
    void enabledDoesNotCoerceStringsOrNumbers() {
        for (Object invalid : new Object[]{"true", "false", 0, 1}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set("dialogue.enabled", invalid);
            assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
        }
    }

    @Test
    void limitsDoNotCoerceStringsFloatingValuesOrOverflow() {
        for (String key : new String[]{"max-sessions", "max-pending-turns"}) {
            for (Object invalid : new Object[]{"4", 4.0, 4.5, true, Long.MAX_VALUE, Long.MIN_VALUE}) {
                MemoryConfiguration config = new MemoryConfiguration();
                config.set("dialogue." + key, invalid);
                assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
            }
        }
    }

    @Test
    void distanceRequiresNumberAndConfigurationIsRequired() {
        for (Object invalid : new Object[]{"6", "NaN", true}) {
            MemoryConfiguration config = new MemoryConfiguration();
            config.set("dialogue.max-distance-blocks", invalid);
            assertThrows(IllegalArgumentException.class, () -> PlayerDialogueSettings.from(config));
        }
        assertThrows(NullPointerException.class, () -> PlayerDialogueSettings.from(null));
    }
}
