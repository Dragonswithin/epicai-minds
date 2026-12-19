package ai.epic.minds.runtime.text;

import java.util.Objects;

/** the maintainer's player-text ingress policy: retain only printable ASCII, without transliteration. */
public final class PlayerText {
    private PlayerText() { }

    /** Bounded player-line admission, with stable reasons and no original unsupported text retained. */
    public record Line(String text, String refusal) { }

    public static Line line(String source, int maximum) {
        if (source == null) {
            return new Line("", "dialogue_input_invalid");
        }
        String kept = filtered(source);
        return new Line(kept, kept.isBlank() ? "dialogue_input_filtered_empty"
                : kept.length() > maximum ? "dialogue_input_invalid" : "");
    }

    public static String filtered(String source) {
        Objects.requireNonNull(source, "source");
        StringBuilder kept = new StringBuilder(source.length());
        for (int index = 0; index < source.length(); index++) {
            char value = source.charAt(index);
            if (value >= 0x20 && value <= 0x7e) {
                kept.append(value);
            }
        }
        return kept.toString();
    }

    /** Diagnostic only for resident/model text; never changes such output. */
    public static boolean hasNonAscii(String text) {
        return text.chars().anyMatch(value -> value > 0x7f);
    }
}
