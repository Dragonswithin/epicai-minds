package ai.epic.minds.runtime.chat;

import java.util.Objects;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;

/** Validated display-only chat styles. Literal payloads, recipients, models, history and logs are never changed here. */
public record MindsChatPresentation(String prefix, String overheardPrefix, String criticalPrefix,
        TextColor prefixColor, TextColor residentNameColor, TextColor residentTextColor,
        TextColor ownEchoColor, TextColor overheardColor, TextColor noticeColor,
        TextColor criticalColor, boolean criticalBold, OverheardDisplay overheardDisplay,
        int captionCharacters, int captionMinTicks, int captionCharactersPerSecond) {
    /** Effective bystander delivery. Historical file values are accepted as overhead-only. */
    public enum OverheardDisplay { OVER_HEAD_ONLY }
    public MindsChatPresentation {
        prefix = "[Minds]".equals(prefix) ? "*" : marker(prefix, "prefix");
        overheardPrefix = marker(overheardPrefix, "overheard-prefix");
        criticalPrefix = criticalPrefix.isEmpty() || "[Action]".equals(criticalPrefix)
                ? "" : marker(criticalPrefix, "critical-prefix");
        Objects.requireNonNull(prefixColor); Objects.requireNonNull(residentNameColor);
        Objects.requireNonNull(residentTextColor); Objects.requireNonNull(ownEchoColor);
        Objects.requireNonNull(overheardColor); Objects.requireNonNull(noticeColor); Objects.requireNonNull(criticalColor);
        Objects.requireNonNull(overheardDisplay);
        if (captionCharacters < 40 || captionCharacters > 160 || captionMinTicks < 40 || captionMinTicks > 200
                || captionCharactersPerSecond < 8 || captionCharactersPerSecond > 40) {
            throw new IllegalArgumentException("Caption size/read-time settings are outside their supported bounds.");
        }
    }

    /** Default private chat and receipt styles. Older shipped markers use the current player-facing form. */
    public static MindsChatPresentation defaults() { return from(new MemoryConfiguration()); }

    public static MindsChatPresentation from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object bold = config.get("chat.critical-bold", true);
        if (!(bold instanceof Boolean)) { throw new IllegalArgumentException("chat.critical-bold must be true or false."); }
        return new MindsChatPresentation(text(config, "prefix", "*"),
                text(config, "overheard-prefix", "[Overheard]"), text(config, "critical-prefix", ""),
                color(config, "prefix-color", "aqua"), color(config, "resident-name-color", "gold"),
                color(config, "resident-text-color", "white"), color(config, "own-echo-color", "gray"),
                color(config, "overheard-color", "dark_gray"), color(config, "notice-color", "aqua"),
                color(config, "critical-color", "yellow"), (Boolean) bold,
                display(text(config, "overheard-display", "over-head only")), integer(config, "caption-characters", 120),
                integer(config, "caption-min-ticks", 60), integer(config, "caption-characters-per-second", 18));
    }

    public Component resident(String name, String recipient, String words, boolean overheard) {
        TextColor names = overheard ? overheardColor : residentNameColor;
        TextColor body = overheard ? overheardColor : residentTextColor;
        return head(overheard).append(Component.text(name, names))
                .append(Component.text(" to " + recipient + ": ", overheard ? overheardColor : ownEchoColor))
                .append(Component.text(words, body));
    }

    public Component playerEcho(String name, String resident, String words, boolean overheard) {
        TextColor color = overheard ? overheardColor : ownEchoColor;
        return head(overheard).append(Component.text(name + " to " + resident + ": " + words, color));
    }

    /** Resident-to-resident speech already carries its exact speaker/listener labels. */
    public Component overheard(String line) { return head(true).append(Component.text(line, overheardColor)); }

    public Component notice(String words) { return head(false).append(Component.text(words, noticeColor)); }

    /** The bold line that marks the end of a player's conversation; the notice color, so it reads as Minds' status. */
    public Component ended(String words) {
        return head(false).append(Component.text(words, noticeColor).decoration(TextDecoration.BOLD, true));
    }

    /** An owner's literal private warning; no model, talk permission or audience decision lives here. */
    public Component warning(String speaker, String words) {
        return head(false).append(Component.text(speaker + ": ", residentNameColor))
                .append(Component.text(words, noticeColor));
    }

    /** Only the authoritative action/price/consent notice channel selects this style; never guess from model words. */
    public Component critical(String words) {
        String terms = criticalPrefix.isEmpty() ? words : criticalPrefix + " " + words;
        return head(false).append(Component.text(terms, criticalColor)
                .decoration(TextDecoration.BOLD, criticalBold));
    }

    private Component head(boolean overheard) {
        Component head = Component.text(prefix + " ", prefixColor);
        return overheard ? head.append(Component.text(overheardPrefix + " ", overheardColor)) : head;
    }

    private static TextColor color(ConfigurationSection config, String key, String fallback) {
        String value = text(config, key, fallback);
        TextColor color = value.startsWith("#") ? TextColor.fromHexString(value) : NamedTextColor.NAMES.value(value);
        if (color == null) { throw new IllegalArgumentException("chat." + key + " must be a named color or #RRGGBB."); }
        return color;
    }

    private static String text(ConfigurationSection config, String key, String fallback) {
        Object value = config.get("chat." + key, fallback);
        if (!(value instanceof String text)) { throw new IllegalArgumentException("chat." + key + " must be text."); }
        return text;
    }

    private static OverheardDisplay display(String value) {
        return switch (value) {
            case "over-head only", "action bar", "chat" -> OverheardDisplay.OVER_HEAD_ONLY;
            default -> throw new IllegalArgumentException("chat.overheard-display must be over-head only, action bar or chat.");
        };
    }

    private static int integer(ConfigurationSection config, String key, int fallback) {
        Object value = config.get("chat." + key, fallback);
        if (!(value instanceof Integer number)) { throw new IllegalArgumentException("chat." + key + " must be an integer."); }
        return number;
    }

    private static String marker(String value, String key) {
        Objects.requireNonNull(value, key);
        if (value.isBlank() || value.length() > 48 || value.chars().anyMatch(Character::isISOControl)
                || value.indexOf('\u2028') >= 0 || value.indexOf('\u2029') >= 0) {
            throw new IllegalArgumentException("chat." + key + " must be one nonblank plain line of at most 48 characters.");
        }
        return value;
    }
}
