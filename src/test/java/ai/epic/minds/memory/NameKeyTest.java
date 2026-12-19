package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Checks the key that what is said of a person is kept under: one key for the ways one name is
 * said, another for another name, and none for what is no name; and which ids a spoken line may
 * be asking after. Pure text.
 */
final class NameKeyTest {
    @Test
    void oneNameSaidDifferentWaysHasOneKeyAndOneId() {
        for (String said : new String[] {"Garrick", "garrick", "  GARRICK ", "Sir Garrick", "Old Garrick of Quillhaven",
                "the Lady Garrick", "Garrick, the mapmaker"}) {
            assertEquals(Optional.of("garrick"), NameKey.of(said), said);
            assertEquals(NameKey.id("Garrick"), NameKey.id(said), said);
        }
        assertEquals(Optional.of("o'brien"), NameKey.of("Captain O'Brien"));
        assertEquals(Optional.of("anne-marie"), NameKey.of("Anne-Marie Dubois"));
    }

    @Test
    void anotherNameIsAnotherPersonAndWhatIsNoNameHasNoKey() {
        assertNotEquals(NameKey.id("Garrick"), NameKey.id("Hilda"));
        assertTrue(NameKey.id("Garrick").isPresent());
        for (String nothing : new String[] {"", "   ", "the", "Sir", "x", "7 9", null}) {
            assertEquals(Optional.empty(), NameKey.of(nothing), String.valueOf(nothing));
            assertEquals(Optional.empty(), NameKey.id(nothing));
        }
    }

    @Test
    void aLineAsksAfterTheNamesItsWordsCouldBeCapitalisedOnesFirstAndNoMoreThanAsked() {
        Set<java.util.UUID> heard = NameKey.heardIn("do you know a man called Orrin, or old Hilda's brother?", 16);

        assertTrue(heard.contains(NameKey.id("Orrin").orElseThrow()));
        assertTrue(heard.contains(NameKey.id("Hilda").orElseThrow()), "a possessive asks after its owner");
        assertTrue(heard.contains(NameKey.id("man").orElseThrow()), "any word could be a name: most ids belong to nobody");
        assertEquals(NameKey.id("Orrin").orElseThrow(), List.copyOf(heard).getFirst(), "a capitalised word comes first");
        assertEquals(List.of(NameKey.id("Orrin").orElseThrow(), NameKey.id("do").orElseThrow()),
                List.copyOf(NameKey.heardIn("do you know a man called Orrin?", 2)), "then the rest in the order said");
        assertEquals(NameKey.heardIn("ORRIN", 4), NameKey.heardIn("orrin orrin", 4), "one id however it is written or repeated");
        assertTrue(NameKey.heardIn("the Sir a x", 4).isEmpty(), "titles and single letters are nobody's key");
        assertTrue(NameKey.heardIn("", 4).isEmpty());
        assertTrue(NameKey.heardIn(null, 4).isEmpty());
        assertTrue(NameKey.heardIn("Orrin", 0).isEmpty());
    }
}
