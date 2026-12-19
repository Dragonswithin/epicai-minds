package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.navigation.VehicleTripSnapshot;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.Objects;

/** Literal current trip evidence, including Core19 carried preparation/placement/recovery phases.
 * Those phases may be pending or unresolved, never proof of an item debit, recovered boat or refund.
 * No UUIDs, predicted position, grant/child data or success inference enters dialogue.
 */
final class VehicleTripContext {
    private VehicleTripContext() { }

    static JsonObject of(ApiResult<VehicleTripSnapshot> read) {
        Objects.requireNonNull(read, "read");
        JsonObject context = new JsonObject();
        if (!read.succeeded() || read.value().isEmpty()) {
            context.addProperty("unknown", read.code());
            return context;
        }
        VehicleTripSnapshot trip = read.value().orElseThrow();
        context.addProperty("phase", trip.phase().name().toLowerCase(Locale.ROOT));
        context.addProperty("kind", trip.kind().name().toLowerCase(Locale.ROOT));
        context.addProperty("vehicle_position_known", trip.vehiclePosition().isPresent());
        context.addProperty("captured_tick", trip.capturedTick());
        return context;
    }
}
