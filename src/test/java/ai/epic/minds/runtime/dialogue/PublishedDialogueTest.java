package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Verifies publication-receipt text and identity shape without Paper or any delivery operation.
 * Source text must remain exact, Unicode-valid, single-line, and bounded in UTF-16 units.
 * These value checks do not prove publication or authorize storing a transcript.
 */
final class PublishedDialogueTest {
    private static final UUID TURN = UUID.fromString("141625e2-5811-45cf-bbe9-bf9337608825");
    private static final UUID ACTOR = UUID.fromString("582b3951-177f-413c-bb7b-8a749728a275");
    private static final UUID CHARACTER = UUID.fromString("4d6e9227-15a4-4326-9371-1143a6f64031");
    private static final UUID PLAYER = UUID.fromString("b2fb6de6-c0b7-490b-bef9-0bb370216e97");
    private static final Instant PUBLISHED = Instant.parse("2026-10-12T12:00:00Z");

    @Test
    void preservesExactSourceAndAllPublicationCorrelation() {
        PublishedDialogue turn = receipt(" Sam ", " Hello, friend! ", " Welcome, friend. ");

        assertEquals(TURN, turn.turnId());
        assertEquals(ACTOR, turn.actorId());
        assertEquals(CHARACTER, turn.characterId());
        assertEquals(PLAYER, turn.playerId());
        assertEquals(" Sam ", turn.playerName());
        assertEquals(" Hello, friend! ", turn.playerText());
        assertEquals(" Welcome, friend. ", turn.residentText());
        assertEquals(PUBLISHED, turn.publishedAt());
    }

    @Test
    void acceptsExactLimitsAndRejectsOneExtraUtf16Unit() {
        String name = "n".repeat(PublishedDialogue.MAX_PLAYER_NAME_CHARACTERS);
        String player = "p".repeat(PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS);
        String resident = "r".repeat(PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS);
        receipt(name, player, resident);

        assertThrows(IllegalArgumentException.class, () -> receipt(name + "n", player, resident));
        assertThrows(IllegalArgumentException.class, () -> receipt(name, player + "p", resident));
        assertThrows(IllegalArgumentException.class, () -> receipt(name, player, resident + "r"));
        receipt("Sam", "a".repeat(512), "Hello.");
        assertThrows(IllegalArgumentException.class, () -> receipt("Sam", "a".repeat(513), "Hello."));
    }

    @Test
    void rejectsEmptyMultilineControlAndMalformedUnicodeSources() {
        for (String invalid : List.of("", " ", "one\ntwo", "one\rtwo", "one\ttwo", "\u0000",
                "one\u2028two", "one\u2029two", "\ud800", "\udc00", "\ud800x")) {
            assertThrows(IllegalArgumentException.class, () -> receipt(invalid, "Hi", "Hello"));
            assertThrows(IllegalArgumentException.class, () -> receipt("Sam", "Hi", invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> receipt("Sam", "\ud83d\udd12", "Hello"));
    }

    @Test
    void requiresAllSourceIdentityAndTimestampFields() {
        assertThrows(NullPointerException.class, () -> new PublishedDialogue(
                null, ACTOR, CHARACTER, PLAYER, "Sam", "Hi", "Hello", PUBLISHED));
        assertThrows(NullPointerException.class, () -> new PublishedDialogue(
                TURN, null, CHARACTER, PLAYER, "Sam", "Hi", "Hello", PUBLISHED));
        assertThrows(NullPointerException.class, () -> new PublishedDialogue(
                TURN, ACTOR, null, PLAYER, "Sam", "Hi", "Hello", PUBLISHED));
        assertThrows(NullPointerException.class, () -> new PublishedDialogue(
                TURN, ACTOR, CHARACTER, null, "Sam", "Hi", "Hello", PUBLISHED));
        assertThrows(NullPointerException.class, () -> new PublishedDialogue(
                TURN, ACTOR, CHARACTER, PLAYER, "Sam", "Hi", "Hello", null));
        assertThrows(NullPointerException.class, () -> receipt(null, "Hi", "Hello"));
        assertThrows(NullPointerException.class, () -> receipt("Sam", null, "Hello"));
        assertThrows(NullPointerException.class, () -> receipt("Sam", "Hi", null));
    }

    private static PublishedDialogue receipt(String name, String player, String resident) {
        return new PublishedDialogue(TURN, ACTOR, CHARACTER, PLAYER, name, player, resident, PUBLISHED);
    }
}
