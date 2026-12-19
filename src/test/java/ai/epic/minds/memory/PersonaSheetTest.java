package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that a {@link PersonaSheet} holds only bounded plain lines, survives its
 * stored form unchanged, and is read from a model's reply with a list that is too long cut to
 * its first three and a part that is too long shortened at a word, any other refusal naming only
 * the part and the check. Nothing here reads a model or a database.
 */
final class PersonaSheetTest {
    static final PersonaSheet MARA = new PersonaSheet("Slow and dry, with a farmer's sayings.",
            List.of("fresh bread", "a clear morning"), List.of("creepers near the wheat"),
            "A raid finding the gate open.", "A second field by the river.",
            "Honest work that never ends.", "Good folk, if nosy.", "Born here; took the farm when her father's knees gave out.");

    @Test
    void aSheetSurvivesItsStoredFormAndIsTrimmed() {
        assertEquals(MARA, PersonaSheet.fromJson(MARA.toJson()));
        assertEquals("fresh bread", new PersonaSheet(" Slow. ", List.of("  fresh bread "), List.of("mud"), "f", "w", "k",
                "n", "p").likes().getFirst());
    }

    @Test
    void aPartThatIsBlankTooLongOrMoreThanOneLineIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> with("speech", " "));
        assertThrows(IllegalArgumentException.class, () -> with("speech", "x".repeat(PersonaSheet.MAX_LINE + 1)));
        assertThrows(IllegalArgumentException.class, () -> with("fear", "one line\nand another"));
        assertThrows(IllegalArgumentException.class, () -> with("past", "x".repeat(PersonaSheet.MAX_PAST + 1)));
        assertEquals(PersonaSheet.MAX_PAST, with("past", "x".repeat(PersonaSheet.MAX_PAST)).past().length());
        assertThrows(IllegalArgumentException.class, () -> new PersonaSheet("s", List.of(), List.of("d"), "f", "w", "k", "n", "p"));
        assertThrows(IllegalArgumentException.class,
                () -> new PersonaSheet("s", List.of("a", "b", "c", "d"), List.of("d"), "f", "w", "k", "n", "p"));
        assertThrows(IllegalArgumentException.class,
                () -> new PersonaSheet("s", List.of("x".repeat(PersonaSheet.MAX_ITEM + 1)), List.of("d"), "f", "w", "k", "n", "p"));
    }

    @Test
    void onlyTheExactStoredShapeReadsAsASheet() {
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson("not json"));
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson("[]"));
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson("{\"speech\":\"s\"}"));
        String extra = MARA.toJson().replaceFirst("\\{", "{\"secret\":\"x\",");
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson(extra));
        String wrongType = MARA.toJson().replace("\"fear\":\"A raid finding the gate open.\"", "\"fear\":7");
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson(wrongType));
        String notAList = MARA.toJson().replace("[\"creepers near the wheat\"]", "\"creepers\"");
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson(notAList));
    }

    @Test
    void aModelsReplyWithAFourthLikeKeepsTheFirstThreeAndIsOtherwiseReadAsStrictly() {
        String four = MARA.toJson().replace("[\"fresh bread\",\"a clear morning\"]",
                "[\"fresh bread\",\"a clear morning\",\"harvest time\",\"a job done well\"]");

        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromJson(four), "the stored form is exact");
        PersonaSheet read = PersonaSheet.fromReply(four);
        assertEquals(List.of("fresh bread", "a clear morning", "harvest time"), read.likes());
        assertEquals(MARA.dislikes(), read.dislikes());
        assertEquals(read, PersonaSheet.fromJson(read.toJson()), "what is kept is a sheet the store reads back");

        assertEquals(MARA, PersonaSheet.fromReply(MARA.toJson()));
        assertThrows(IllegalArgumentException.class, () -> PersonaSheet.fromReply(four.replace("fresh bread", " ")));
        assertThrows(IllegalArgumentException.class,
                () -> PersonaSheet.fromReply(MARA.toJson().replace("[\"fresh bread\",\"a clear morning\"]", "[]")));
        assertThrows(IllegalArgumentException.class,
                () -> PersonaSheet.fromReply(MARA.toJson().replaceFirst("\\{", "{\"secret\":\"x\",")));
    }

    @Test
    void aModelsOverLongPartIsShortenedAtAWordAndAnyOtherRefusalNamesOnlyThePartAndCheck() {
        String longPast = "You were born in the mill house by the river and learned the stones from your mother. "
                .repeat(3) + "You took the farm when your father's knees gave out, and you have kept it since then.";
        String longWork = "You work the field from dawn to dusk and never quite finish, " .repeat(4);
        String longLike = "the smell of the bakery on a cold morning before anyone wakes";
        String reply = MARA.toJson().replace("\"Born here; took the farm when her father's knees gave out.\"",
                "\"" + longPast + "\"").replace("\"Honest work that never ends.\"", "\"" + longWork + "\"")
                .replace("\"fresh bread\"", "\"" + longLike + "\"").replace("\"A raid finding the gate open.\"",
                        "\"A raid finding the gate open.\\nOr worse.\"");

        PersonaSheet read = PersonaSheet.fromReply(reply);

        assertTrue(read.past().length() <= PersonaSheet.MAX_PAST && read.past().endsWith("mother."), read.past());
        assertTrue(read.work().length() <= PersonaSheet.MAX_LINE && read.work().endsWith("."), read.work());
        assertFalse(read.work().endsWith(",."), read.work());
        assertTrue(read.likes().getFirst().length() <= PersonaSheet.MAX_ITEM
                && longLike.startsWith(read.likes().getFirst()), read.likes().getFirst());
        assertEquals("A raid finding the gate open. Or worse.", read.fear(), "a line break becomes a space");
        assertEquals(read, PersonaSheet.fromJson(read.toJson()), "what is kept is a sheet the store reads back");

        PersonaSheet.Rejected blank = assertThrows(PersonaSheet.Rejected.class,
                () -> PersonaSheet.fromReply(MARA.toJson().replace("\"Good folk, if nosy.\"", "\" \"")));
        assertEquals("neighbours_blank", blank.code());
        assertEquals("parts", assertThrows(PersonaSheet.Rejected.class,
                () -> PersonaSheet.fromReply("{\"speech\":\"s\"}")).code());
        assertEquals("not_object", assertThrows(PersonaSheet.Rejected.class,
                () -> PersonaSheet.fromReply("Here is the sheet you asked for")).code());
        assertEquals("speech_over_200", assertThrows(PersonaSheet.Rejected.class,
                () -> PersonaSheet.fromJson(MARA.toJson().replace("Slow and dry, with a farmer's sayings.",
                        "x".repeat(201)))).code(), "the stored form is still exact");
    }

    private static PersonaSheet with(String part, String value) {
        return new PersonaSheet(part.equals("speech") ? value : "s", List.of("l"), List.of("d"),
                part.equals("fear") ? value : "f", "w", "k", "n", part.equals("past") ? value : "p");
    }
}
