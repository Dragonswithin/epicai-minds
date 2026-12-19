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
 * What a language model wrote, once, about one Villagers character: the colour its stable traits
 * do not give.
 *
 * <p>A character's traits ({@code PersonaTraits}) say where it stands on fixed scales; the sheet
 * says who it is: how it talks, what it likes and cannot abide, what it fears and wishes for, what
 * it makes of its work and its neighbours, and a line of its past. It is written by one model
 * request, kept by {@link PersonaStore} under the character's id and never rewritten, so the
 * character stays the same person in every conversation and after every restart. A replacement
 * resident is another character and gets its own.
 *
 * <p>Every part is one bounded plain line, because the whole sheet is put into every prompt for
 * that character: each sentence at most {@link #MAX_LINE} characters ({@link #MAX_PAST} for the
 * past), each like or dislike at most {@link #MAX_ITEM}, one to {@link #MAX_ITEMS} of each. The
 * constructor refuses anything else, so a sheet that exists is always safe to store and to show a
 * model. {@link #toJson} and {@link #fromJson} are the stored form: one JSON object with exactly
 * these members. {@link #fromReply} reads the same object as a model wrote it and is lenient in
 * two things only, because the rest of such a sheet is as good as any other: of a list longer
 * than {@link #MAX_ITEMS} it keeps the first that many (a model asked for up to three likes writes
 * four about one time in six), and a part longer than its bound is shortened at a word
 * ({@link #shortened}), at the last sentence's end inside the bound when there is one (on the test server
 * eight of thirty-seven sheets written by 2026-11-15 were thrown away whole, each paid for). The
 * model is asked for less than the bounds ({@link #ASK_LINE}, {@link #ASK_PAST}, {@link #ASK_ITEM})
 * so that an overrun seldom reaches them. Every other refusal is a {@link Rejected} whose
 * {@link Rejected#code} names only the part and the check, never a word of the reply, so that it
 * may be logged. This value is immutable and reads nothing.
 *
 * @param speech how the character talks, in one sentence
 * @param likes things it likes
 * @param dislikes things it dislikes
 * @param fear what it fears
 * @param wish what it wishes for
 * @param work what it makes of its work
 * @param neighbours what it makes of the people around it
 * @param past a line or two of its past
 */
public record PersonaSheet(String speech, List<String> likes, List<String> dislikes, String fear, String wish,
                           String work, String neighbours, String past) {
    /** Longest sentence of a sheet, in characters, the past excepted. */
    public static final int MAX_LINE = 200;
    /** Longest past, in characters. */
    public static final int MAX_PAST = 300;
    /** Longest single like or dislike, in characters. */
    public static final int MAX_ITEM = 60;
    /** Most likes, and most dislikes. */
    public static final int MAX_ITEMS = 3;
    /** The length a model is asked to keep a sentence within, under {@link #MAX_LINE}. */
    public static final int ASK_LINE = 150;
    /** The length a model is asked to keep the past within, under {@link #MAX_PAST}. */
    public static final int ASK_PAST = 240;
    /** The length a model is asked to keep a like or dislike within, under {@link #MAX_ITEM}. */
    public static final int ASK_ITEM = 40;
    private static final Set<String> MEMBERS =
            Set.of("speech", "likes", "dislikes", "fear", "wish", "work", "neighbours", "past");

    /**
     * A sheet refused, with a code safe to log: the part and the check it failed, such as
     * {@code past_blank} or {@code likes_not_list}, and nothing of the text.
     */
    public static final class Rejected extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final String code;

        Rejected(String code, String message) {
            super(message);
            this.code = code;
        }

        /** The part and the check, in lower case words joined by underscores. */
        public String code() {
            return code;
        }
    }

    public PersonaSheet {
        speech = line(speech, "speech", MAX_LINE);
        likes = items(likes, "likes");
        dislikes = items(dislikes, "dislikes");
        fear = line(fear, "fear", MAX_LINE);
        wish = line(wish, "wish", MAX_LINE);
        work = line(work, "work", MAX_LINE);
        neighbours = line(neighbours, "neighbours", MAX_LINE);
        past = line(past, "past", MAX_PAST);
    }

    /** The stored form: one JSON object with a member for each part. */
    public String toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("speech", speech);
        json.add("likes", array(likes));
        json.add("dislikes", array(dislikes));
        json.addProperty("fear", fear);
        json.addProperty("wish", wish);
        json.addProperty("work", work);
        json.addProperty("neighbours", neighbours);
        json.addProperty("past", past);
        return json.toString();
    }

    /**
     * Reads a sheet from its stored form.
     *
     * @throws IllegalArgumentException when the text is not that object or a part breaks its bound
     */
    public static PersonaSheet fromJson(String text) {
        return read(text, false);
    }

    /**
     * Reads a sheet from a model's reply: the stored form, except that likes and dislikes beyond
     * the first {@link #MAX_ITEMS} are left out, and a part longer than its bound is shortened at a
     * word with its line breaks made spaces ({@link #shortened}), instead of failing the sheet.
     *
     * @throws Rejected when the text is not that object or any other bound is broken; its code
     *     names only the part and the check
     */
    public static PersonaSheet fromReply(String text) {
        return read(text, true);
    }

    /**
     * A part cut to its bound at a word: at the end of the last sentence inside the bound when
     * that keeps at least half of it, otherwise at the last space, with a full stop for a
     * sentence ({@code sentence}) and none for a like or dislike. Text within its bound is
     * returned as it is.
     */
    static String shortened(String text, int most, boolean sentence) {
        String trimmed = text.strip().replaceAll("\\s+", " ");
        if (trimmed.length() <= most) {
            return trimmed;
        }
        if (sentence) {
            for (int at = most - 1; at >= most / 2; at--) {
                char end = trimmed.charAt(at);
                if ((end == '.' || end == '!' || end == '?') && (at + 1 == trimmed.length()
                        || Character.isWhitespace(trimmed.charAt(at + 1)))) {
                    return trimmed.substring(0, at + 1);
                }
            }
        }
        int room = sentence ? most - 1 : most;
        int space = trimmed.lastIndexOf(' ', room);
        String cut = (space > 0 ? trimmed.substring(0, space) : trimmed.substring(0, room)).strip();
        cut = cut.replaceAll("[\\s,;:\\-–—]+$", "");
        return sentence && !cut.isEmpty() ? cut + "." : cut;
    }

    private static PersonaSheet read(String text, boolean lenient) {
        Objects.requireNonNull(text, "text");
        JsonObject json;
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) {
                throw new Rejected("not_object", "A character sheet is one JSON object.");
            }
            json = parsed.getAsJsonObject();
        } catch (JsonParseException malformed) {
            throw new Rejected("not_object", "A character sheet is one JSON object.");
        }
        if (!json.keySet().equals(MEMBERS)) {
            throw new Rejected("parts", "A character sheet has exactly its eight parts.");
        }
        return new PersonaSheet(text(json, "speech", lenient, MAX_LINE), texts(json, "likes", lenient),
                texts(json, "dislikes", lenient), text(json, "fear", lenient, MAX_LINE),
                text(json, "wish", lenient, MAX_LINE), text(json, "work", lenient, MAX_LINE),
                text(json, "neighbours", lenient, MAX_LINE), text(json, "past", lenient, MAX_PAST));
    }

    private static String text(JsonObject json, String member, boolean lenient, int most) {
        JsonElement value = json.get(member);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new Rejected(member + "_not_text", "Character sheet part " + member + " is not text.");
        }
        return lenient ? shortened(value.getAsString(), most, true) : value.getAsString();
    }

    private static List<String> texts(JsonObject json, String member, boolean lenient) {
        JsonElement value = json.get(member);
        if (value == null || !value.isJsonArray()) {
            throw new Rejected(member + "_not_list", "Character sheet part " + member + " is not a list.");
        }
        List<String> items = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new Rejected(member + "_not_list_of_text", "Character sheet part " + member
                        + " is not a list of text.");
            }
            items.add(lenient ? shortened(item.getAsString(), MAX_ITEM, false) : item.getAsString());
        }
        return lenient && items.size() > MAX_ITEMS ? items.subList(0, MAX_ITEMS) : items;
    }

    private static JsonArray array(List<String> items) {
        JsonArray array = new JsonArray();
        items.forEach(array::add);
        return array;
    }

    private static List<String> items(List<String> items, String part) {
        Objects.requireNonNull(items, part);
        if (items.isEmpty() || items.size() > MAX_ITEMS) {
            throw new Rejected(part + "_count", "Character sheet part " + part + " has one to " + MAX_ITEMS + " items.");
        }
        List<String> cleaned = new ArrayList<>();
        for (String item : items) {
            cleaned.add(line(item, part, MAX_ITEM));
        }
        return List.copyOf(cleaned);
    }

    /** One trimmed, non-blank line without control characters, within its bound. */
    private static String line(String value, String part, int most) {
        Objects.requireNonNull(value, part);
        String trimmed = value.strip();
        if (trimmed.isEmpty() || trimmed.length() > most || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new Rejected(part + (trimmed.isEmpty() ? "_blank" : trimmed.length() > most ? "_over_" + most
                    : "_not_one_line"), "Character sheet part " + part + " is not one line of at most " + most
                    + " characters.");
        }
        return trimmed;
    }
}
