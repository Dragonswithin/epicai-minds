package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Checks how a line is fitted to the label over a resident's head: cut at a word with an
 * ellipsis when it is one line, and laid out as a few whole lines when it is a longer reply.
 * Pure text; nothing is shown anywhere.
 */
final class ResidentSpeechPortTest {
    @Test
    void aLineIsCutAtAWordWithAnEllipsisAndOneThatFitsIsLeftAlone() {
        assertEquals("Morning, Tom.", ResidentSpeechPort.shortened("Morning, Tom.", 128));
        assertEquals("The gate sticks again and\u2026",
                ResidentSpeechPort.shortened("The gate sticks again and nobody mends it.", 28));
        assertEquals(28, ResidentSpeechPort.shortened("x".repeat(60), 28).length(),
                "a word too long to cut at is cut where it must be");
        assertEquals(128, ResidentSpeechPort.shortened("y".repeat(128), 128).length());
        assertEquals("", ResidentSpeechPort.shortened("too long", 1), "nothing of it can be shown");
    }

    @Test
    void aLongerReplyIsLaidOutAsWholeLinesAndTheLastOneSaysWhenThereWasMore() {
        assertEquals(List.of("Morning, Tom."), ResidentSpeechPort.pages("  Morning, Tom. ", 128, 3));
        assertEquals(List.of("The gate sticks again and", "nobody mends it."),
                ResidentSpeechPort.pages("The gate sticks again and nobody mends it.", 28, 3));

        List<String> three = ResidentSpeechPort.pages(
                "One two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen.", 20, 3);
        assertEquals(List.of("One two three four", "five six seven eight", "nine ten eleven\u2026"), three);
        assertTrue(three.stream().allMatch(line -> line.length() <= 20));

        assertEquals(List.of("x".repeat(20), "x".repeat(10)), ResidentSpeechPort.pages("x".repeat(30), 20, 3),
                "a word too long to cut at is cut where it must be");
        assertEquals(List.of(), ResidentSpeechPort.pages("   ", 20, 3));
        assertEquals(List.of("One two three four\u2026"),
                ResidentSpeechPort.pages("One two three four five six.", 20, 1), "one line is the cut line");
    }
}
