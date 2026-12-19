package ai.epic.minds.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;

/**
 * Strict parsing of untrusted provider JSON, shared by the provider codecs.
 *
 * <p>Rejects duplicate keys, trailing content, invalid Unicode and nesting beyond 32 containers.
 * Failures throw and carry no response data; each codec turns them into a stable reason.
 */
final class StrictJson {
    private static final int MAX_DEPTH = 32;

    private StrictJson() {}

    static JsonElement parse(String value) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(value))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement result = readValue(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Trailing JSON content.");
            }
            return result;
        }
    }

    static JsonObject object(JsonElement value) {
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException("Expected object.");
        }
        return value.getAsJsonObject();
    }

    static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string.");
        }
        return value.getAsString();
    }

    static void requireUnicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            if (Character.isHighSurrogate(current)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new IllegalArgumentException("Unpaired Unicode surrogate.");
                }
            } else if (Character.isLowSurrogate(current)) {
                throw new IllegalArgumentException("Unpaired Unicode surrogate.");
            }
        }
    }

    private static JsonElement readValue(JsonReader reader, int depth) throws IOException {
        JsonToken token = reader.peek();
        if ((token == JsonToken.BEGIN_ARRAY || token == JsonToken.BEGIN_OBJECT) && depth >= MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting exceeds the limit.");
        }
        return switch (token) {
            case BEGIN_OBJECT -> {
                reader.beginObject();
                JsonObject result = new JsonObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    requireUnicode(key);
                    if (result.has(key)) {
                        throw new IllegalArgumentException("Duplicate JSON field.");
                    }
                    result.add(key, readValue(reader, depth + 1));
                }
                reader.endObject();
                yield result;
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                JsonArray result = new JsonArray();
                while (reader.hasNext()) {
                    result.add(readValue(reader, depth + 1));
                }
                reader.endArray();
                yield result;
            }
            case STRING -> {
                String result = reader.nextString();
                requireUnicode(result);
                yield new JsonPrimitive(result);
            }
            case NUMBER -> new JsonPrimitive(new BigDecimal(reader.nextString()));
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new IllegalArgumentException("Expected JSON value.");
        };
    }
}
