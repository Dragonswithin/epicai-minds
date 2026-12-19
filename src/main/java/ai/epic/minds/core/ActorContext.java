package ai.epic.minds.core;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.BodyEvidenceSnapshot;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import java.util.Objects;

/**
 * Immutable Core evidence captured for one actor's memory and language context.
 *
 * <p>{@link ActorContextReader} captures these values on the server thread. Consumers may
 * carry them to background memory or inference work without retaining a Bukkit entity. The
 * registry identity remains authoritative when a provider body is absent or replaced.
 * Physical and hunger results retain unavailable, unsupported, and failed outcomes: missing
 * evidence never means a healthy actor or a current position. Each Core snapshot carries its
 * own capture time; the registry position may be older than the live state reads.
 *
 * @param actor durable identity, ownership, binding, and retained position evidence
 * @param physical current physical evidence or the precise reason it could not be captured
 * @param bodyEvidence same-capture native geometry and own equipment, or explicit unavailable evidence
 * @param hunger current hunger evidence or the precise reason it could not be captured
 */
public record ActorContext(
        ActorSnapshot actor,
        ApiResult<PhysicalStateSnapshot> physical,
        ApiResult<HungerSnapshot> hunger,
        ApiResult<BodyEvidenceSnapshot> bodyEvidence
) {
    /** Rejects absent sections and successful evidence attributed to a different actor. */
    public ActorContext {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(physical, "physical");
        Objects.requireNonNull(hunger, "hunger");
        Objects.requireNonNull(bodyEvidence, "bodyEvidence");
        bodyEvidence.value().ifPresent(value -> {
            if (!actor.actorId().equals(value.actorId()) || !actor.bindingAvailable()
                    || !ActorProviderKey.paperMannequin(value.bodyId()).equals(actor.providerKey())
                    || physical.value().isEmpty() || hunger.value().isEmpty()
                    || physical.value().orElseThrow() != value.physical()
                    || hunger.value().orElseThrow() != value.hunger()) {
                throw new IllegalArgumentException("Atomic body evidence must match the current binding and physical sections.");
            }
        });
        physical.value().ifPresent(value -> {
            if (!actor.actorId().equals(value.actorId())) {
                throw new IllegalArgumentException("physical evidence belongs to another actor");
            }
        });
        hunger.value().ifPresent(value -> {
            if (!actor.actorId().equals(value.actorId())) {
                throw new IllegalArgumentException("hunger evidence belongs to another actor");
            }
        });
    }
}
