package ai.epic.minds.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What two residents said to each other when they stopped to talk, and what each takes away from
 * it, as one model request wrote it.
 *
 * <p>The two are called first and second, in the order the request named them, so nothing here
 * holds an identifier. The exchange is {@link #MIN_LINES} to {@link #MAX_LINES} spoken lines, each
 * one bounded plain line of at most {@link #MAX_LINE_CHARACTERS}; a resident may speak twice
 * running. Each side then has a {@link ConversationRecollection}: what it will remember of the
 * talk and what it now thinks of the other, exactly as a talk with a player leaves them.
 * {@link #fromJson} and {@link #toJson} are the wire form between a provider's reply and its
 * caller. This value checks shape only: it does not know whether a line was in keeping with
 * what the speaker knew, which is the prompt's and the selection's job. Immutable; reads nothing.
 *
 * @param lines what was said, in order
 * @param first what the first resident takes away
 * @param second what the second resident takes away
 */
public record ResidentExchange(List<Line> lines, ConversationRecollection first, ConversationRecollection second) {
    /** Fewest lines that make an exchange: one each way. */
    public static final int MIN_LINES = 2;
    /** Most lines one exchange holds. */
    public static final int MAX_LINES = 6;
    /** Longest spoken line, in characters. */
    public static final int MAX_LINE_CHARACTERS = 240;
    private static final Set<String> MEMBERS = Set.of("lines", "first", "second");
    private static final Set<String> LINE_MEMBERS = Set.of("speaker", "text");

    public ResidentExchange {
        lines = List.copyOf(lines);
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        if (lines.size() < MIN_LINES || lines.size() > MAX_LINES) {
            throw new IllegalArgumentException("An exchange is " + MIN_LINES + " to " + MAX_LINES + " lines.");
        }
        if (lines.stream().allMatch(Line::firstSpeaks) || lines.stream().noneMatch(Line::firstSpeaks)) {
            throw new IllegalArgumentException("Both residents speak in an exchange.");
        }
    }

    /**
     * One spoken line.
     *
     * @param firstSpeaks true when the first resident says it, false for the second
     * @param text what is said aloud, one plain line
     */
    public record Line(boolean firstSpeaks, String text) {
        public Line {
            text = Objects.requireNonNull(text, "text").strip();
            if (text.isEmpty() || text.length() > MAX_LINE_CHARACTERS || text.codePoints().anyMatch(value ->
                    Character.isISOControl(value) || Character.getType(value) == Character.LINE_SEPARATOR
                            || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
                throw new IllegalArgumentException("A spoken line is one plain line of at most "
                        + MAX_LINE_CHARACTERS + " characters.");
            }
        }
    }

    /** The wire form: {@code {"lines":[{"speaker":"first","text":"..."}],"first":{...},"second":{...}}}. */
    public String toJson() {
        JsonArray spoken = new JsonArray();
        for (Line line : lines) {
            JsonObject item = new JsonObject();
            item.addProperty("speaker", line.firstSpeaks() ? "first" : "second");
            item.addProperty("text", line.text());
            spoken.add(item);
        }
        JsonObject json = new JsonObject();
        json.add("lines", spoken);
        json.add("first", JsonParser.parseString(first.toJson()));
        json.add("second", JsonParser.parseString(second.toJson()));
        return json.toString();
    }

    /**
     * Reads an exchange from its wire form, or from a model's reply in that shape.
     *
     * @throws IllegalArgumentException when the text is not that object or a part breaks its bounds
     */
    public static ResidentExchange fromJson(String text) {
        Objects.requireNonNull(text, "text");
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (JsonParseException malformed) {
            throw new IllegalArgumentException("A residents' exchange is one JSON object.");
        }
        if (!parsed.isJsonObject() || !parsed.getAsJsonObject().keySet().equals(MEMBERS)) {
            throw new IllegalArgumentException("A residents' exchange has exactly its three members.");
        }
        JsonObject object = parsed.getAsJsonObject();
        if (!object.get("lines").isJsonArray() || !object.get("first").isJsonObject()
                || !object.get("second").isJsonObject()) {
            throw new IllegalArgumentException("An exchange member has the wrong type.");
        }
        List<Line> lines = new ArrayList<>();
        for (JsonElement element : object.getAsJsonArray("lines")) {
            if (!element.isJsonObject() || !element.getAsJsonObject().keySet().equals(LINE_MEMBERS)) {
                throw new IllegalArgumentException("A spoken line has exactly a speaker and a text.");
            }
            JsonObject item = element.getAsJsonObject();
            if (!string(item.get("speaker")) || !string(item.get("text"))) {
                throw new IllegalArgumentException("A spoken line member has the wrong type.");
            }
            String speaker = item.get("speaker").getAsString();
            if (!speaker.equals("first") && !speaker.equals("second")) {
                throw new IllegalArgumentException("A line is spoken by the first or the second resident.");
            }
            lines.add(new Line(speaker.equals("first"), item.get("text").getAsString()));
        }
        return new ResidentExchange(lines, ConversationRecollection.fromJson(object.get("first").toString()),
                ConversationRecollection.fromJson(object.get("second").toString()));
    }

    private static boolean string(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }
}
