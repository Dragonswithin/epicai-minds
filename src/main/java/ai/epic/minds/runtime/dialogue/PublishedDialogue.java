package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded, ephemeral receipt for one player message and a resident reply accepted by Paper's send path.
 *
 * <p>The publication owner creates this value only after sending the reply, preserving the exact
 * admitted player and resident text. Player speech uses the shared ingress filter, including
 * direct history/recollection receipts; resident text and unasked stage directions are unchanged.
 * It is not proof that a human heard the reply, a durable exactly-once
 * delivery record, or evidence that either speaker's claims are true. Character identity remains
 * distinct from the historical Core actor slot; player identity scopes the private recent-turn
 * context. {@link ConversationMemoryWriter} has a conversation's receipts turned into a few
 * durable memories when it ends, but a receipt itself is not a transcript journal and performs
 * no I/O or lifecycle work.
 *
 * <p>A turn the resident began unasked, its first word or a farewell of its own
 * ({@link ResidentFarewell}), keeps its stage direction as {@code playerText} for the record with
 * {@code playerSpoke} false: the player said nothing, so {@link #playerLine} is empty and no check
 * of what a player said (a name, a view of somebody, a promise, a meeting) reads the direction as
 * theirs.
 *
 * <p>All text limits count Java UTF-16 code units. Text must be nonblank, valid Unicode on one
 * plain-text line after the player ingress filter; validation never truncates an admitted
 * source or changes resident words or unasked directions.
 */
public record PublishedDialogue(
        UUID turnId,
        UUID actorId,
        UUID characterId,
        UUID playerId,
        String playerName,
        String playerText,
        String residentText,
        Instant publishedAt,
        boolean playerSpoke
) {
    public static final int MAX_PLAYER_NAME_CHARACTERS = 64;
    public static final int MAX_PLAYER_TEXT_CHARACTERS = 512;
    /** The provider contract's dialogue limit, so every reply a provider may return can be published. */
    public static final int MAX_RESIDENT_TEXT_CHARACTERS = LanguageModelRequest.MAX_DIALOGUE_TEXT_CHARACTERS;

    public PublishedDialogue {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(publishedAt, "publishedAt");
        if (playerSpoke) {
            playerText = ai.epic.minds.runtime.text.PlayerText.filtered(playerText);
        }
        requireText(playerName, MAX_PLAYER_NAME_CHARACTERS, "playerName");
        requireText(playerText, MAX_PLAYER_TEXT_CHARACTERS, "playerText");
        requireText(residentText, MAX_RESIDENT_TEXT_CHARACTERS, "residentText");
    }

    /** A turn answering a line the player said. */
    public PublishedDialogue(UUID turnId, UUID actorId, UUID characterId, UUID playerId, String playerName,
                             String playerText, String residentText, Instant publishedAt) {
        this(turnId, actorId, characterId, playerId, playerName, playerText, residentText, publishedAt, true);
    }

    /** What the player said in this turn; empty for one the resident began unasked. */
    public String playerLine() {
        return playerSpoke ? playerText : "";
    }

    static String requireText(String text, int maximum, String field) {
        Objects.requireNonNull(text, field);
        if (text.length() > maximum || text.isBlank()) {
            throw new IllegalArgumentException(field + " is outside its character budget.");
        }
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) {
                    throw new IllegalArgumentException(field + " must contain valid Unicode.");
                }
            } else if (Character.isLowSurrogate(character)) {
                throw new IllegalArgumentException(field + " must contain valid Unicode.");
            } else if (Character.isISOControl(character) || character == '\u2028' || character == '\u2029') {
                throw new IllegalArgumentException(field + " must be one plain-text line.");
            }
        }
        return text;
    }
}
