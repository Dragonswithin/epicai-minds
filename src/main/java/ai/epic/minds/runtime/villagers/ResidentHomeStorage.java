package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerResidentService;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** A complete historical observation of this character's own still-claimed chest. The owner retains the claim. */
public record ResidentHomeStorage(UUID actorId, UUID characterId, Instant observedAt, Map<String, Integer> items) {
    public ResidentHomeStorage {
        Objects.requireNonNull(actorId);
        Objects.requireNonNull(characterId);
        Objects.requireNonNull(observedAt);
        items = Map.copyOf(items);
        if (items.size() > 27 || items.entrySet().stream().anyMatch(e -> e.getValue() <= 0
                || e.getKey().length() > 128 || !e.getKey().matches("[a-z0-9_.-]+:[a-z0-9/._-]+"))) {
            throw new IllegalArgumentException("Invalid observed home contents.");
        }
    }

    /** The server-thread context reader checks the API version and current character before this optional read. */
    static Optional<ResidentHomeStorage> read(VillagerResidentService residents, ActorId actor, UUID character) {
        try {
            var result = residents.homeStorage(actor, character);
            if (result == null || !result.succeeded()) { return Optional.empty(); }
            var observation = result.value().orElseThrow();
            if (!actor.equals(observation.actorId()) || !character.equals(observation.identityId())) { return Optional.empty(); }
            return Optional.of(new ResidentHomeStorage(actor.value(), character, observation.observedAt(), observation.itemCounts()));
        } catch (RuntimeException | LinkageError unavailable) {
            return Optional.empty();
        }
    }
}
