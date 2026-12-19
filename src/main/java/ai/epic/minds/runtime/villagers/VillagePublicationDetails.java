package ai.epic.minds.runtime.villagers;

import ai.epic.villagers.api.VillagerVillageEvent;
import ai.epic.villagers.api.VillagerResidentProfile;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Explicit factual archive payload; no provider, player name lookup or reflective object serialization. */
final class VillagePublicationDetails {
    private VillagePublicationDetails() { }

    static String capture(VillagerVillageEvent event) {
        JsonObject data = new JsonObject();
        data.addProperty("schema", 1); data.addProperty("tick", event.serverTick()); data.addProperty("raid", event.raid());
        data.addProperty("members_known", event.villageMembers().isPresent());
        event.villageMembers().ifPresent(members -> {
            JsonArray pairs = new JsonArray();
            members.forEach(member -> {
                JsonObject pair = new JsonObject(); pair.addProperty("actor", member.actorId().value().toString());
                pair.addProperty("character", member.characterId().toString()); pairs.add(pair);
            });
            data.add("members", pairs);
        });
        event.name().ifPresent(name -> data.addProperty("name", name));
        event.place().ifPresent(place -> {
            JsonObject value = new JsonObject(); value.addProperty("kind", place.kind().name());
            value.addProperty("label", place.label()); value.addProperty("world", place.position().worldId().toString());
            value.addProperty("world_key", place.position().worldKey());
            value.addProperty("x", place.position().x()); value.addProperty("y", place.position().y());
            value.addProperty("z", place.position().z()); value.addProperty("yaw", place.position().yaw());
            value.addProperty("pitch", place.position().pitch());
            place.ownerIdentityId().ifPresent(id -> value.addProperty("owner", id.toString())); data.add("place", value);
        });
        event.visit().ifPresent(visit -> {
            JsonObject value = new JsonObject(); value.addProperty("id", visit.visitId().value().toString());
            value.addProperty("actor", visit.trader().actorId().value().toString());
            value.addProperty("character", visit.trader().identityId().toString());
            value.addProperty("home", visit.homeVillage()); value.addProperty("host", visit.hostVillage());
            value.addProperty("state", visit.state().name()); value.addProperty("started_tick", visit.startedTick());
            visit.arrivedTick().ifPresent(tick -> value.addProperty("arrived_tick", tick));
            visit.endedTick().ifPresent(tick -> value.addProperty("ended_tick", tick));
            visit.outcome().ifPresent(outcome -> value.addProperty("outcome", outcome));
            JsonArray goods = new JsonArray();
            visit.carried().forEach(line -> {
                JsonObject item = new JsonObject(); item.addProperty("item", line.item().value());
                item.addProperty("amount", line.amount()); goods.add(item);
            });
            value.add("carried", goods); JsonArray wanted = new JsonArray();
            visit.wanted().forEach(item -> wanted.add(item.value())); value.add("wanted", wanted);
            data.add("visit", value);
        });
        event.kill().ifPresent(kill -> {
            JsonObject value = new JsonObject(); value.addProperty("character", kill.identityId().toString());
            value.addProperty("entity_type", kill.entityTypeKey()); value.addProperty("world", kill.worldId().toString());
            value.addProperty("x", kill.x()); value.addProperty("y", kill.y()); value.addProperty("z", kill.z());
            data.add("kill", value);
        });
        event.killerProfile().ifPresent(profile -> data.add("killer_profile", profile(profile)));
        return data.toString();
    }

    private static JsonObject profile(VillagerResidentProfile profile) {
        JsonObject value = new JsonObject(); value.addProperty("character", profile.identityId().toString());
        value.addProperty("actor", profile.actorId().value().toString()); value.addProperty("name", profile.identityName());
        value.addProperty("profession", profile.professionId()); value.addProperty("profession_name", profile.professionDisplayName());
        value.addProperty("gender", profile.genderId()); value.addProperty("schedule", profile.scheduleKind().name());
        value.addProperty("owner_namespace", profile.ownerKey().namespace());
        value.addProperty("owner_key", profile.ownerKey().value()); value.addProperty("bed_slot", profile.bedSlotKey());
        value.addProperty("village", profile.villageKey()); value.addProperty("recorded_at", profile.createdAtMillis());
        return value;
    }
}
