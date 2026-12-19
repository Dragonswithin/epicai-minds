package ai.epic.minds.runtime.villagers;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Supplies a labelled waiting response only after an explicit correlated model-busy outcome.
 *
 * <p>Normal dialogue remains model-generated. Only dialogue unavailability with the exact reason
 * {@code model_queue_full} or {@code model_busy} is transformed; failures, disabled
 * inference, stale/foreign results, and memory summaries retain their original result. The busy
 * reason remains attached under {@link LanguageModelResult.Status#BUSY_FALLBACK} rather than
 * claiming successful generation. Nothing here publishes dialogue, writes memory, accesses a
 * provider, or claims that an actor is doing physical work.
 *
 * <p>For an entire simple English name/introduction question, an already-captured Villagers name
 * can accompany the waiting response. Other dialogue gets only the generic waiting text. The
 * profile supplies the exact name; there is no local catalog or caller-name inference. A malformed
 * name on a recognized identity question preserves unavailability. The caller must validate the
 * captured character binding before this pure transformation and again before publication.
 */
public final class BusyDialogueFallback {
    private static final String WAITING_TEXT = "Give me a moment, please.";
    private static final int MAX_NAME_CHARACTERS = 128;
    private static final Pattern NAME_QUESTION = Pattern.compile(
            "(?:what is your name|what's your name|who are you|tell me your name|introduce yourself)[?.]?");

    private BusyDialogueFallback() {}

    /**
     * Applies the busy-only policy without changing request correlation or hiding the busy reason.
     *
     * @throws IllegalArgumentException if the captured profile belongs to a different actor
     */
    public static LanguageModelResult apply(
            LanguageModelRequest request, VillagerMindContext resident, LanguageModelResult result
    ) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(resident, "resident");
        Objects.requireNonNull(result, "result");
        if (!request.actorId().equals(resident.actorId())) {
            throw new IllegalArgumentException("Busy dialogue profile belongs to a different actor.");
        }
        if (!result.matches(request) || request.intent() != LanguageModelRequest.Intent.DIALOGUE
                || result.status() != LanguageModelResult.Status.UNAVAILABLE
                || !("model_queue_full".equals(result.reason()) || "model_busy".equals(result.reason()))) {
            return result;
        }
        String question = normalize(request.input());
        String name = resident.displayName();
        boolean validName = validName(name);
        if (validName) {
            String address = normalize(name) + ",";
            if (question.startsWith(address)) {
                question = question.substring(address.length()).stripLeading();
            }
        }
        if (NAME_QUESTION.matcher(question).matches()) {
            return validName ? LanguageModelResult.busyFallback(
                    request, "I'm " + name + ". " + WAITING_TEXT, result.reason()) : result;
        }
        return LanguageModelResult.busyFallback(request, WAITING_TEXT, result.reason());
    }

    private static boolean validName(String name) {
        if (name.isBlank() || name.length() > MAX_NAME_CHARACTERS) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char value = name.charAt(i);
            if (Character.isHighSurrogate(value)) {
                if (++i >= name.length() || !Character.isLowSurrogate(name.charAt(i))) {
                    return false;
                }
            } else if (Character.isLowSurrogate(value)) {
                return false;
            }
        }
        return name.codePoints().noneMatch(value -> Character.isISOControl(value)
                || Character.getType(value) == Character.FORMAT
                || Character.getType(value) == Character.LINE_SEPARATOR
                || Character.getType(value) == Character.PARAGRAPH_SEPARATOR);
    }

    private static String normalize(String value) {
        StringBuilder normalized = new StringBuilder(value.length());
        boolean space = false;
        for (int index = 0; index < value.length();) {
            int point = value.codePointAt(index);
            index += Character.charCount(point);
            if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
                space = !normalized.isEmpty();
                continue;
            }
            if (space) {
                normalized.append(' ');
                space = false;
            }
            normalized.appendCodePoint(point == '\u2018' || point == '\u2019' ? '\'' : point);
        }
        return normalized.toString().toLowerCase(Locale.ROOT);
    }
}
