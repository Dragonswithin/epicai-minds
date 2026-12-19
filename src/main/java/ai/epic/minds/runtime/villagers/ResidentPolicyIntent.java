package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.minds.core.ActorContext;
import ai.epic.villagers.api.VillagerResidentService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Captured owner reservations joined to the current body, never an explanation of its terrain or pose. */
public record ResidentPolicyIntent(Optional<Evidence> evidence) {
    /** No successful matching owner read; absence never means idle or no work. */
    public static final ResidentPolicyIntent UNKNOWN = new ResidentPolicyIntent(Optional.empty());

    public ResidentPolicyIntent {
        Objects.requireNonNull(evidence, "evidence");
    }

    /** Detached, bounded owner evidence without service references or inferred physical targets. */
    public record Evidence(UUID actorId, UUID characterId, UUID bodyId, long capturedTick, List<String> reasons) {
        public Evidence {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(characterId, "characterId");
            Objects.requireNonNull(bodyId, "bodyId");
            reasons = List.copyOf(reasons);
            if (reasons.size() > 32 || reasons.stream().anyMatch(reason -> reason.isBlank() || reason.length() > 160)) {
                throw new IllegalArgumentException("Owner reservations must be bounded recorded labels.");
            }
        }
    }

    /** Called only inside the reader's server-thread and provider availability boundary. */
    static ResidentPolicyIntent read(VillagerResidentService service, ActorId actor, UUID character) {
        try {
            var result = service.policyActivity(actor);
            if (result == null || !result.succeeded()) {
                return UNKNOWN;
            }
            var policy = result.value().orElseThrow();
            if (!actor.equals(policy.actorId()) || !character.equals(policy.identityId())) {
                return UNKNOWN;
            }
            return new ResidentPolicyIntent(Optional.of(new Evidence(actor.value(), character, policy.bodyId(),
                    policy.capturedTick(), policy.reservations().stream().map(value -> value.reason()).toList())));
        } catch (RuntimeException | LinkageError failure) {
            return UNKNOWN;
        }
    }

    /** Rechecks incarnation, binding and tick age against this turn's actual Core capture. No IDs leave this method. */
    public JsonObject project(UUID character, ActorContext core) {
        JsonObject result = new JsonObject();
        var physical = core.physical().value();
        if (evidence.isEmpty() || physical.isEmpty()) {
            result.addProperty("unknown", "current_policy_intent_not_confirmed");
            return result;
        }
        Evidence value = evidence.orElseThrow();
        long now = physical.orElseThrow().capturedTick();
        if (!value.actorId().equals(core.actor().actorId().value()) || !value.characterId().equals(character)
                || !core.actor().bindingAvailable()
                || !ActorProviderKey.paperMannequin(value.bodyId()).equals(core.actor().providerKey())
                || value.capturedTick() > now || now - value.capturedTick() > 40) {
            result.addProperty("unknown", "current_policy_intent_not_confirmed");
            return result;
        }
        result.addProperty("meaning", "recorded owner intentions; may be postponed; not physical execution or location");
        JsonArray reservations = new JsonArray();
        value.reasons().forEach(reason -> {
            JsonObject reservation = new JsonObject();
            reservation.addProperty("recorded_reason", reason);
            reservation.addProperty("intended_target", "unknown");
            reservations.add(reservation);
        });
        result.add("reservations", reservations);
        result.addProperty("empty_means", "no reservation recorded; not proof of idleness or absence of work");
        return result;
    }
}
