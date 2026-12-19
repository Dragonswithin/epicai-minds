package ai.epic.minds.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/** Explicit immutable storage format. Neither Java reflection nor API implementation objects enter history. */
public final class VillageHistoryCodec {
    private VillageHistoryCodec() { }

    public static String encode(VillageHistoryEvent event) {
        JsonObject row = new JsonObject();
        row.addProperty("schema", 1);
        row.addProperty("source", event.sourceId().toString());
        row.addProperty("event", event.eventId().toString());
        row.addProperty("world", event.worldId().toString());
        row.addProperty("sequence", event.sequence());
        row.addProperty("village", event.villageKey());
        row.addProperty("kind", event.kind());
        row.addProperty("at", event.occurredAt().toString());
        row.addProperty("details", event.details());
        row.addProperty("projection_known", event.projectionKnown());
        event.memory().ifPresent(memory -> {
            JsonObject value = new JsonObject();
            value.addProperty("kind", memory.kind());
            memory.subject().ifPresent(id -> value.addProperty("subject", id.toString()));
            memory.subjectName().ifPresent(name -> value.addProperty("name", name));
            memory.cause().ifPresent(cause -> value.addProperty("cause", cause));
            value.addProperty("raid", memory.raid());
            JsonArray members = new JsonArray();
            for (VillageHistoryEvent.Member member : memory.witnesses()) {
                JsonObject pair = new JsonObject();
                pair.addProperty("actor", member.actorId().toString());
                pair.addProperty("character", member.characterId().toString());
                members.add(pair);
            }
            value.add("members", members);
            row.add("projection", value);
        });
        return row.toString();
    }

    public static VillageHistoryEvent decode(String payload) {
        if (payload == null || payload.length() > 262144) throw new IllegalArgumentException("Invalid history payload.");
        JsonObject row = JsonParser.parseString(payload).getAsJsonObject();
        if (row.get("schema").getAsInt() != 1) throw new IllegalArgumentException("Unknown village history schema.");
        Optional<VillageHistoryEvent.Projection> memory = Optional.empty();
        if (row.has("projection")) {
            JsonObject value = row.getAsJsonObject("projection");
            var members = new ArrayList<VillageHistoryEvent.Member>();
            for (var entry : value.getAsJsonArray("members")) {
                JsonObject pair = entry.getAsJsonObject();
                members.add(new VillageHistoryEvent.Member(UUID.fromString(pair.get("actor").getAsString()),
                        UUID.fromString(pair.get("character").getAsString())));
            }
            memory = Optional.of(new VillageHistoryEvent.Projection(value.get("kind").getAsString(),
                    text(value, "subject").map(UUID::fromString), text(value, "name"), text(value, "cause"),
                    value.get("raid").getAsBoolean(), members));
        }
        return new VillageHistoryEvent(UUID.fromString(row.get("source").getAsString()),
                UUID.fromString(row.get("event").getAsString()), UUID.fromString(row.get("world").getAsString()),
                row.get("sequence").getAsLong(), row.get("village").getAsString(), row.get("kind").getAsString(),
                Instant.parse(row.get("at").getAsString()), row.get("details").getAsString(),
                row.get("projection_known").getAsBoolean(), memory);
    }

    private static Optional<String> text(JsonObject value, String key) {
        return value.has(key) ? Optional.of(value.get(key).getAsString()) : Optional.empty();
    }

    public static String hash(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
