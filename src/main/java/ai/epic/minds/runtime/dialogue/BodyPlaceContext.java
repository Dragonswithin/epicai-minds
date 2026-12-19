package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.state.BodyEvidenceSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Same-capture native body facts without identity UUIDs, world coordinates or inferred trap causes. */
final class BodyPlaceContext {
    private BodyPlaceContext() { }

    static JsonObject of(ApiResult<BodyEvidenceSnapshot> read) {
        if (read == null || !read.succeeded()) {
            return unknown("current_atomic_body_evidence_unavailable");
        }
        BodyEvidenceSnapshot body = read.value().orElseThrow();
        JsonObject place = new JsonObject();
        place.addProperty("body_subject", "you, the resident speaking");
        place.addProperty("binding", "current body and world validated at this capture");
        var bounds = body.bounds();
        JsonObject size = new JsonObject();
        size.addProperty("width_blocks", bounds.maxX() - bounds.minX());
        size.addProperty("height_blocks", bounds.maxY() - bounds.minY());
        size.addProperty("depth_blocks", bounds.maxZ() - bounds.minZ());
        place.add("native_body_size", size);
        place.addProperty("core_persisted_held_flag", body.coreHeld());
        place.addProperty("native_immovable", body.nativeImmovable());
        place.addProperty("native_pose_fixed", body.fixedNativePose());
        place.addProperty("held_duration", "unknown");
        place.addProperty("stuck_state", "unknown");
        if (body.contacts().isPresent()) {
            var value = body.contacts().orElseThrow();
            JsonObject contacts = new JsonObject();
            contacts.addProperty("horizontal_collision", value.horizontalCollision());
            contacts.addProperty("vertical_collision", value.verticalCollision());
            contacts.addProperty("collision_below", value.verticalCollisionBelow());
            contacts.addProperty("meaning", "native contact flags; not a cause, route certificate or trapped verdict");
            place.add("native_contacts", contacts);
        } else {
            place.add("native_contacts", unknown("native_contacts_not_available"));
        }
        if (body.geometryUnknown().isPresent()) {
            place.add("cells", unknown("complete_native_geometry_not_available"));
        } else {
            JsonArray cells = new JsonArray();
            body.cells().forEach(cell -> {
                JsonObject fact = cell(cell);
                JsonArray roles = new JsonArray();
                cell.roles().stream().sorted().forEach(role -> roles.add(ObservedBodyContext.words(role.name())));
                fact.add("spatial_roles", roles);
                cells.add(fact);
            });
            place.add("cells", cells);
            place.addProperty("cell_coverage", "complete bounded native body/below/feet/eye capture; roles are not support claims");
        }
        var support = body.nativeSupport();
        JsonObject storedSupport;
        if (support.unknown().isPresent()) {
            storedSupport = unknown("stored_native_support_not_available");
        } else if (support.position().isEmpty()) {
            storedSupport = new JsonObject();
            storedSupport.addProperty("state", "native reports no stored support");
        } else if (support.cell().isEmpty()) {
            storedSupport = unknown("stored_support_cell_not_available");
        } else {
            storedSupport = cell(support.cell().orElseThrow());
        }
        storedSupport.addProperty("meaning", "stored native support; not fresh collision or path certification");
        place.add("stored_native_support", storedSupport);
        JsonObject held = new JsonObject();
        if (body.equipmentAvailable()) {
            held.addProperty("main_hand", body.mainHand().map(item -> ObservedBodyContext.words(item.value())).orElse("empty"));
            held.addProperty("off_hand", body.offHand().map(item -> ObservedBodyContext.words(item.value())).orElse("empty"));
            held.addProperty("stack_counts", "not read here");
        } else {
            held = unknown("native_held_equipment_not_available");
        }
        place.add("actual_held_item_types", held);
        var span = body.stillness();
        JsonObject stillness = new JsonObject();
        if (span.samples() > 1) {
            stillness.addProperty("observed_seconds", (span.throughTick() - span.fromTick()) / 20.0);
        } else {
            stillness.addProperty("duration", "unknown; only this tick was observed");
        }
        stillness.addProperty("meaning", "consecutive equal-position observations only; gaps reset; not held or trapped duration");
        place.add("observed_stillness", stillness);
        return place;
    }

    private static JsonObject cell(BodyEvidenceSnapshot.Cell cell) {
        JsonObject fact = new JsonObject();
        fact.addProperty("block_state", ObservedBodyContext.words(cell.blockState()));
        fact.addProperty("fluid_type", ObservedBodyContext.words(cell.fluidKey()));
        fact.addProperty("fluid_height_in_cell", cell.fluidHeight());
        return fact;
    }

    private static JsonObject unknown(String reason) {
        JsonObject result = new JsonObject();
        result.addProperty("unknown", reason);
        return result;
    }
}
