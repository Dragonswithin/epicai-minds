package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/** Configured soft language guidance, never a truncator, parser limit or provider token change. */
public record ReplyLength(int minSentences, int maxSentences, int softCharacters) {
    /** the maintainer chose one to two sentences; about 240 characters is the controller's soft target. */
    public static final ReplyLength DEFAULT = new ReplyLength(1, 2, 240);

    public ReplyLength {
        if (minSentences < 1 || maxSentences < minSentences || maxSentences > 6
                || softCharacters < 40 || softCharacters > LanguageModelRequest.MAX_DIALOGUE_TEXT_CHARACTERS) {
            throw new IllegalArgumentException("Soft reply length requires 1..6 sentences and 40..1024 characters.");
        }
    }

    /** Parsed once on the server thread during enable; no provider or world access. */
    public static ReplyLength from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        return new ReplyLength(integer(config, "reply-min-sentences", DEFAULT.minSentences),
                integer(config, "reply-max-sentences", DEFAULT.maxSentences),
                integer(config, "reply-soft-characters", DEFAULT.softCharacters));
    }

    String guidance() {
        String length = "Speak your immediate answer in " + minSentences + " to " + maxSentences
                + " short sentences. Stop as soon as the visitor has an answer. A few plain words can be enough. "
                + "Leave advice for someone who asks. Aim to stay under about " + softCharacters
                + " characters. This is a soft target: keep all required price and consent terms whole; never truncate or omit them to meet it.";
        return minSentences == 1 ? length : length + " Put your first sentence in text and continue this configured range in detail.";
    }

    private static int integer(ConfigurationSection config, String key, int fallback) {
        Object value = config.get("dialogue." + key, fallback);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException("dialogue." + key + " must be an integer.");
        }
        long number = ((Number) value).longValue();
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Soft reply length is outside the integer range.");
        }
        return (int) number;
    }
}
