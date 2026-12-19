package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.MusicTaste.Feeling;
import ai.epic.minds.runtime.dialogue.MusicTaste.Kind;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link MusicTaste}: that a character's taste is its own and always the same,
 * that it never dislikes what it likes best, how a music library's genre words fall into kinds,
 * and that drawing a taste took nothing from the places a character's traits are drawn at.
 */
final class MusicTasteTest {
    @Test
    void aCharactersTasteIsAlwaysTheSameAndVariesFromOneCharacterToAnother() {
        Set<Kind> liked = EnumSet.noneOf(Kind.class);
        Set<Level> fondness = EnumSet.noneOf(Level.class);
        for (long index = 1; index <= 400; index++) {
            UUID character = new UUID(0x6d75736963L, index);
            MusicTaste taste = MusicTaste.of(character);
            assertEquals(taste, MusicTaste.of(character));
            assertNotEquals(taste.liked(), taste.disliked());
            liked.add(taste.liked());
            fondness.add(taste.fondness());
        }
        assertEquals(EnumSet.allOf(Kind.class), liked, "every kind is somebody's favourite");
        assertEquals(EnumSet.allOf(Level.class), fondness);
        assertThrows(IllegalArgumentException.class, () -> new MusicTaste(Level.MIDDLE, Kind.ROCK, Kind.ROCK));
    }

    @Test
    void aLibrarysGenreFallsIntoAKindByThePlainWordsInIt() {
        assertEquals(Optional.of(Kind.ROCK), Kind.of("Rock"));
        assertEquals(Optional.of(Kind.ROCK), Kind.of("Heavy Metal"));
        assertEquals(Optional.of(Kind.ROCK), Kind.of("Pop Rock"), "the harder word wins");
        assertEquals(Optional.of(Kind.ROCK), Kind.of("Hardcore"), "and is not taken for a film score");
        assertEquals(Optional.of(Kind.DANCE), Kind.of("Electronic"));
        assertEquals(Optional.of(Kind.RAP), Kind.of("Hip-Hop"));
        assertEquals(Optional.of(Kind.JAZZ), Kind.of("Rhythm & Blues"));
        assertEquals(Optional.of(Kind.CLASSICAL), Kind.of("Soundtrack"));
        assertEquals(Optional.of(Kind.FOLK), Kind.of("Country"));
        assertEquals(Optional.of(Kind.POP), Kind.of("K-Pop"));
        assertEquals(Optional.empty(), Kind.of("Spoken Word"));
        assertEquals(Optional.empty(), Kind.of(""));
    }

    @Test
    void aTuneIsLikedOrDislikedByItsKindAloneAndTheTasteReadsAsWordsToTheCharacter() {
        MusicTaste taste = new MusicTaste(Level.VERY_LOW, Kind.FOLK, Kind.ROCK);

        assertEquals(Feeling.LIKES, taste.feeling("Folk"));
        assertEquals(Feeling.DISLIKES, taste.feeling("Hard Rock"));
        assertEquals(Feeling.NEITHER, taste.feeling("Jazz"));
        assertEquals(Feeling.NEITHER, taste.feeling("Spoken Word"));
        assertEquals("You have no ear for music: most of it is noise to you, and you would sooner have quiet. What "
                + "pleases you most is plain songs sung to a fiddle or a few strings; what you cannot abide is loud, "
                + "driving music with hard drums.", taste.words());
        assertTrue(new MusicTaste(Level.VERY_HIGH, Kind.JAZZ, Kind.POP).words().startsWith("You love music"));
    }

    @Test
    void theTasteIsDrawnAtPlacesNoTraitHas() {
        for (PersonaTraits.Trait trait : PersonaTraits.Trait.values()) {
            int place = PersonaTraits.place(trait);
            assertFalse(place >= PersonaTraits.FIRST_FREE_PLACE && place <= PersonaTraits.FIRST_FREE_PLACE + 2,
                    trait + " is drawn where the taste in music is; give it a place after that");
        }
        assertThrows(IllegalArgumentException.class, () -> PersonaTraits.draw(UUID.randomUUID(), 15));
    }
}
