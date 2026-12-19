package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable participants captured on Paper's server thread for one private resident conversation.
 * Villagers supplies character identity/name; Core supplies the actor/body association. Player
 * identity/name comes from Paper. This value owns no live objects and is not itself publication
 * authority: {@link PlayerDialoguePort} must revalidate all fields before sending a reply.
 */
public record DialogueTarget(UUID actorId, UUID characterId, UUID entityId, UUID playerId,
                             String playerName, String residentName) {
    public DialogueTarget {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(playerId, "playerId");
        playerName = name(playerName, 64);
        residentName = name(residentName, 128);
    }

    private static String name(String value, int max) {
        Objects.requireNonNull(value, "name");
        if (value.isBlank() || value.length() > max || value.codePoints().anyMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.LINE_SEPARATOR
                || Character.getType(c) == Character.PARAGRAPH_SEPARATOR
                || Character.getType(c) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Dialogue names must be bounded plain text.");
        }
        return value;
    }
}
