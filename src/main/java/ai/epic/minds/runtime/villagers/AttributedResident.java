package ai.epic.minds.runtime.villagers;

import java.util.Objects;
import java.util.UUID;

/**
 * The Villagers character an actor-slot event belongs to, as {@link VillagerContextReader#residentAt}
 * resolved it on the Paper server thread.
 *
 * <p>An immutable EpicAI-Minds projection that carries no Villagers type, so event ingestion can
 * hold it without linking the optional Villagers API.
 *
 * @param characterId the durable character incarnation, the key its memories are stored under
 * @param name the Villagers-owned name other residents remember this character by
 */
public record AttributedResident(UUID characterId, String name) {
    public AttributedResident {
        Objects.requireNonNull(characterId, "characterId");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("An attributed resident needs a name.");
        }
    }
}
