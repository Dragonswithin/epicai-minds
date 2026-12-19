package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates opt-in player dialogue, bounded session/turn admission, live proximity in blocks and
 * the hearing bounds for {@code ActorHearingLog} (radius around players, actors listened to),
 * the silence that ends a conversation in {@link PlayerDialogueService#sweep()}, whether a
 * resident may be offered actions at all ({@code dialogue.actions-enabled}, default true; which
 * actions are possible is Villagers' own setting), and whether a resident may pass on to one
 * player what it knows of another ({@code dialogue.gossip-enabled}, default true; how much each
 * resident passes on is its own nature, decided by {@link TurnMemories}), and how near a resident
 * another player holding the talk permission hears a conversation with it
 * ({@code dialogue.overhear-radius-blocks}, default 12; 0 lets nobody overhear), and how many
 * players may talk with one resident at once ({@code dialogue.max-players-per-resident},
 * default 4; 1 gives each resident to one player at a time), and whether a resident is told what
 * music can be heard where it stands ({@code dialogue.music-enabled}, default true; it matters only
 * where the NavidromeCraft plugin is installed, and {@link MusicKnowledge} decides what is told), and
 * whether a resident and a player may agree a meeting ({@code dialogue.appointments}, default false;
 * it needs actions, since the places come from the turn's menu, and {@link Appointments} decides),
 * and how long a talk may run in all before the resident takes its leave
 * ({@code dialogue.max-talk-minutes}, default 10; {@link ResidentFarewell} ends it).
 * What a resident asks for what it tells only for pay is not set here: its scale and every other
 * factor are EpicAI-Core's ({@code economy.factors.minds.*}, read by {@link TalkEconomy}).
 * Parsed once on enable without world, database or model access. Config defaults/ranges are
 * documented at {@code src/main/resources/config.yml}.
 */
public record PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                     double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                     boolean actionsEnabled, boolean gossipEnabled, double overhearRadius,
                                     int maxPlayersPerResident, boolean musicEnabled, boolean appointmentsEnabled,
                                     int maxTalkMinutes) {
    /** Default {@code dialogue.idle-timeout-seconds}. */
    public static final int DEFAULT_IDLE_TIMEOUT_SECONDS = 300;
    /** Default {@code dialogue.overhear-radius-blocks}. */
    public static final double DEFAULT_OVERHEAR_RADIUS = 12.0;
    /** Default {@code dialogue.max-players-per-resident}. */
    public static final int DEFAULT_PLAYERS_PER_RESIDENT = 4;
    /** Default {@code dialogue.max-talk-minutes} ("change that to 10"). */
    public static final int DEFAULT_MAX_TALK_MINUTES = 10;

    /** Settings with the default hearing radius (24 blocks), actor bound (32) and idle timeout. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, 24.0, 32, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    /** Settings whose residents may be offered actions. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds, true);
    }

    /** Settings whose residents gossip as their natures have it. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, true);
    }

    /** Settings whose conversations are overheard at the default radius. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled, boolean gossipEnabled) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, gossipEnabled, DEFAULT_OVERHEAR_RADIUS);
    }

    /** Settings whose residents each talk with up to the default number of players. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled, boolean gossipEnabled, double overhearRadius) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, gossipEnabled, overhearRadius, DEFAULT_PLAYERS_PER_RESIDENT);
    }

    /** Settings whose residents are told of the music they can hear. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled, boolean gossipEnabled, double overhearRadius,
                                  int maxPlayersPerResident) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, gossipEnabled, overhearRadius, maxPlayersPerResident, true);
    }

    /** Settings in which no meeting is agreed. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled, boolean gossipEnabled, double overhearRadius,
                                  int maxPlayersPerResident, boolean musicEnabled) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, gossipEnabled, overhearRadius, maxPlayersPerResident, musicEnabled, false);
    }

    /** Settings whose talks run up to the default length. */
    public PlayerDialogueSettings(boolean enabled, int maxSessions, int maxPendingTurns, double maxDistance,
                                  double hearingRadius, int maxHearingActors, int idleTimeoutSeconds,
                                  boolean actionsEnabled, boolean gossipEnabled, double overhearRadius,
                                  int maxPlayersPerResident, boolean musicEnabled, boolean appointmentsEnabled) {
        this(enabled, maxSessions, maxPendingTurns, maxDistance, hearingRadius, maxHearingActors, idleTimeoutSeconds,
                actionsEnabled, gossipEnabled, overhearRadius, maxPlayersPerResident, musicEnabled, appointmentsEnabled,
                DEFAULT_MAX_TALK_MINUTES);
    }

    public PlayerDialogueSettings {
        if (maxTalkMinutes < 1 || maxTalkMinutes > 30) {
            throw new IllegalArgumentException("A talk's length must be 1..30 minutes.");
        }
        if (!(overhearRadius >= 0 && overhearRadius <= 64)) {
            throw new IllegalArgumentException("The overhearing radius must be 0..64 blocks.");
        }
        if (maxPlayersPerResident < 1 || maxPlayersPerResident > 8) {
            throw new IllegalArgumentException("Players for each resident must be 1..8.");
        }
        if (!(hearingRadius >= 4 && hearingRadius <= 64) || maxHearingActors < 1 || maxHearingActors > 256) {
            throw new IllegalArgumentException("Invalid dialogue hearing radius or actor bound.");
        }
        if (idleTimeoutSeconds < 30 || idleTimeoutSeconds > 3600) {
            throw new IllegalArgumentException("Dialogue idle timeout must be 30..3600 seconds.");
        }
        if (maxSessions < 1 || maxSessions > 256 || maxPendingTurns < 1 || maxPendingTurns > 128
                || maxPendingTurns > maxSessions || !Double.isFinite(maxDistance)
                || maxDistance < 2 || maxDistance > 16) {
            throw new IllegalArgumentException("Invalid player dialogue admission or distance limits.");
        }
    }

    public static PlayerDialogueSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object enabled = config.get("dialogue.enabled", false);
        Object distance = config.get("dialogue.max-distance-blocks", 6.0);
        Object hearing = config.get("dialogue.hearing-radius-blocks", 24.0);
        Object actions = config.get("dialogue.actions-enabled", true);
        Object gossip = config.get("dialogue.gossip-enabled", true);
        Object overhear = config.get("dialogue.overhear-radius-blocks", DEFAULT_OVERHEAR_RADIUS);
        Object music = config.get("dialogue.music-enabled", true);
        Object appointments = config.get("dialogue.appointments", false);
        if (!(enabled instanceof Boolean flag) || !(distance instanceof Number number)
                || !(hearing instanceof Number radius) || !(actions instanceof Boolean acting)
                || !(gossip instanceof Boolean gossiping) || !(overhear instanceof Number overhearing)
                || !(music instanceof Boolean hearingMusic) || !(appointments instanceof Boolean meeting)) {
            throw new IllegalArgumentException("Dialogue enabled, actions-enabled, gossip-enabled, music-enabled and "
                    + "appointments must be boolean and distances must be numeric.");
        }
        return new PlayerDialogueSettings(flag, integer(config, "max-sessions", 64),
                integer(config, "max-pending-turns", 16), number.doubleValue(), radius.doubleValue(),
                integer(config, "max-hearing-actors", 32),
                integer(config, "idle-timeout-seconds", DEFAULT_IDLE_TIMEOUT_SECONDS), acting, gossiping,
                overhearing.doubleValue(), integer(config, "max-players-per-resident", DEFAULT_PLAYERS_PER_RESIDENT),
                hearingMusic, meeting, integer(config, "max-talk-minutes", DEFAULT_MAX_TALK_MINUTES));
    }

    private static int integer(ConfigurationSection config, String key, int fallback) {
        Object value = config.get("dialogue." + key, fallback);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException("Dialogue limits must be integers.");
        }
        long number = ((Number) value).longValue();
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Dialogue limit is outside the integer range.");
        }
        return (int) number;
    }
}
