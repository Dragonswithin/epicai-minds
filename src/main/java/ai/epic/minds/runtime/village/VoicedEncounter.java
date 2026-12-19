package ai.epic.minds.runtime.village;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Public context of one actual Villagers encounter with a line delivered over a resident's head.
 * VillageTalk captures the two original characters and the last displayed line for each recipient.
 * Player dialogue uses only its own visitor's line, and never imports an unpublished exchange or another player's words.
 */
public record VoicedEncounter(ResidentEncounterPort.Encounter encounter, String firstName, String secondName,
                             Map<UUID, String> heard) {
    public VoicedEncounter {
        heard = Map.copyOf(heard);
    }

    /** Names the companion only when both the addressed actor and its character match the original pair. */
    public Optional<String> companion(UUID actor, UUID character) {
        if (encounter.firstActor().equals(actor) && encounter.firstCharacter().equals(character)) {
            return Optional.of(secondName);
        }
        return encounter.secondActor().equals(actor) && encounter.secondCharacter().equals(character)
                ? Optional.of(firstName) : Optional.empty();
    }
}
