package ai.epic.minds.runtime.review;

import java.util.UUID;

/** An operator's record of a single admitted line, publication, or terminal failure. */
public record ConversationEntry(UUID conversation, UUID turn, String turnType, String event, String source, UUID character,
        String residentName, UUID player, UUID otherCharacter, String otherResidentName, String text) { }
