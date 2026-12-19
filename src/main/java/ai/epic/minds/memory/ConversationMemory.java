package ai.epic.minds.memory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One thing a character will remember of a conversation, as a model wrote it when the
 * conversation ended: a sentence in the character's own voice, what it is about, and whether it
 * was told in confidence.
 *
 * <p>A conversation yields at most {@link #MAX_PER_CONVERSATION} of these, each one bounded plain
 * line of at most {@link #MAX_TEXT_CHARACTERS}, with a topic from {@link #TOPICS}. The topic and
 * the confidence mark are what let a resident's own nature decide, in code, what it later repeats
 * to somebody else; the text is what it recalls. {@link ConversationRecollection} holds a
 * conversation's memories together with the opinion it left, and owns their wire form. This
 * value checks shape only. It does not establish that the sentence is true, and a memory is a
 * recollection for a character to draw on, never an instruction or proof that something
 * happened. Immutable; reads nothing.
 *
 * @param text the recollection, one plain sentence
 * @param topic its subject, one of {@link #TOPICS}
 * @param confidential whether the player asked for it to be kept, or it was plainly private
 */
public record ConversationMemory(String text, String topic, boolean confidential) {
    /** Longest recollection, in characters. */
    public static final int MAX_TEXT_CHARACTERS = 240;
    /** Most memories one conversation yields. */
    public static final int MAX_PER_CONVERSATION = 3;
    /** A memory about the player themselves: who they are, where they are from, what they seek. */
    public static final String PERSONAL = "personal";
    /**
     * A promise made in a conversation, by the player or by the character, in the words of the one
     * who made it; {@code Dealings} decides which are kept and when one is settled.
     */
    public static final String PROMISE = "promise";
    /**
     * The subjects a memory can have. All but the last three are subjects a villager may like to
     * talk about.
     */
    public static final List<String> TOPICS = List.of("weather", "trade", "building", "travel", "food", "tales",
            "danger", "animals", "work", "people", "places", "past", PROMISE, PERSONAL, "other");
    private static final Set<String> MEMBERS = Set.of("text", "topic", "confidential");

    public ConversationMemory {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(topic, "topic");
        text = text.strip();
        if (text.isEmpty() || text.length() > MAX_TEXT_CHARACTERS || text.codePoints().anyMatch(value ->
                Character.isISOControl(value) || Character.getType(value) == Character.LINE_SEPARATOR
                        || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("A conversation memory is one plain line of at most "
                    + MAX_TEXT_CHARACTERS + " characters.");
        }
        if (!TOPICS.contains(topic)) {
            throw new IllegalArgumentException("Unknown conversation memory topic.");
        }
    }

    /** This memory as one member of a recollection's wire form. */
    JsonObject toJsonObject() {
        JsonObject item = new JsonObject();
        item.addProperty("text", text);
        item.addProperty("topic", topic);
        item.addProperty("confidential", confidential);
        return item;
    }

    /**
     * Reads one memory from a recollection's wire form.
     *
     * @throws IllegalArgumentException when the element is not a memory or breaks its bounds
     */
    static ConversationMemory fromJsonElement(JsonElement element) {
        if (!element.isJsonObject() || !element.getAsJsonObject().keySet().equals(MEMBERS)) {
            throw new IllegalArgumentException("A conversation memory has exactly its three members.");
        }
        JsonObject item = element.getAsJsonObject();
        if (!string(item.get("text")) || !string(item.get("topic")) || !item.get("confidential").isJsonPrimitive()
                || !item.get("confidential").getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("A conversation memory member has the wrong type.");
        }
        return new ConversationMemory(item.get("text").getAsString(), item.get("topic").getAsString(),
                item.get("confidential").getAsBoolean());
    }

    private static boolean string(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }
}
