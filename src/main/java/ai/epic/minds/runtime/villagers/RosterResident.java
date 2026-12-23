package ai.epic.minds.runtime.villagers;

import java.util.Objects;
import java.util.UUID;

/**
 * One resident Villagers has recorded, as {@link VillagerContextReader#roster} lists it: the ids and
 * the few words an operator needs to tell it from the others.
 *
 * <p>An immutable EpicAI-Minds projection that carries no Villagers type, so the AI tools can hold it
 * without linking the optional Villagers API. A recorded resident is not proof of a living body.
 *
 * @param characterId the durable character, the key its memories are stored under
 * @param actorId the Core actor of its population slot, which a replacement takes over
 * @param name its recorded name, which others may share
 * @param professionLabel Villagers' display label for its profession
 * @param village the key of its village
 */
public record RosterResident(UUID characterId, UUID actorId, String name, String professionLabel, String village) {
    public RosterResident {
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(professionLabel, "professionLabel");
        Objects.requireNonNull(village, "village");
    }
}
