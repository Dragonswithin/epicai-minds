package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Checks what two residents' exchange may hold and the wire form a provider's reply and its
 * caller share: both must speak, in two to six bounded lines, and any other shape is refused
 * rather than repaired. Pure values only; no model, storage or clock takes part.
 */
final class ResidentExchangeTest {
    private static final ConversationRecollection HERS = new ConversationRecollection(
            List.of(new ConversationMemory("Tom told me the gate sticks.", "building", false)), "Tom is steady.");
    private static final ConversationRecollection HIS = new ConversationRecollection(List.of(), "");

    @Test
    void theWireFormRoundTripsWithEachSpeakerAndWhatEachTakesAway() {
        ResidentExchange talk = new ResidentExchange(List.of(new ResidentExchange.Line(true, "  Morning, Tom.  "),
                new ResidentExchange.Line(false, "Morning. The gate \"sticks\" again.")), HERS, HIS);

        String json = talk.toJson();

        assertEquals("{\"lines\":[{\"speaker\":\"first\",\"text\":\"Morning, Tom.\"},"
                + "{\"speaker\":\"second\",\"text\":\"Morning. The gate \\\"sticks\\\" again.\"}],"
                + "\"first\":" + HERS.toJson() + ",\"second\":" + HIS.toJson() + "}", json);
        assertEquals(talk, ResidentExchange.fromJson(json));
        assertEquals("Morning, Tom.", talk.lines().getFirst().text());
    }

    @Test
    void anExchangeIsTwoToSixBoundedLinesInWhichBothSpeak() {
        ResidentExchange.Line she = new ResidentExchange.Line(true, "Morning.");
        ResidentExchange.Line he = new ResidentExchange.Line(false, "Morning.");
        assertEquals(6, new ResidentExchange(List.of(she, he, she, he, she, he), HERS, HIS).lines().size());
        assertEquals(3, new ResidentExchange(List.of(she, she, he), HERS, HIS).lines().size(), "one may speak twice running");
        for (List<ResidentExchange.Line> lines : List.of(List.<ResidentExchange.Line>of(), List.of(she),
                List.of(she, she), List.of(he, he, he), List.of(she, he, she, he, she, he, she))) {
            assertThrows(IllegalArgumentException.class, () -> new ResidentExchange(lines, HERS, HIS));
        }
        for (String text : List.of("", "  ", "x".repeat(241), "two\nlines", "bad break")) {
            assertThrows(IllegalArgumentException.class, () -> new ResidentExchange.Line(true, text));
        }
        assertEquals(240, new ResidentExchange.Line(false, "x".repeat(240)).text().length());
        assertThrows(NullPointerException.class, () -> new ResidentExchange(List.of(she, he), null, HIS));
    }

    @Test
    void anyOtherShapeIsRefusedNotRepaired() {
        String lines = "[{\"speaker\":\"first\",\"text\":\"A.\"},{\"speaker\":\"second\",\"text\":\"B.\"}]";
        String nothing = ConversationRecollection.NOTHING.toJson();
        for (String invalid : List.of("", "not json", "[]", "{}",
                "{\"lines\":" + lines + ",\"first\":" + nothing + "}",
                "{\"lines\":" + lines + ",\"first\":" + nothing + ",\"second\":" + nothing + ",\"extra\":1}",
                "{\"lines\":{},\"first\":" + nothing + ",\"second\":" + nothing + "}",
                "{\"lines\":" + lines + ",\"first\":[],\"second\":" + nothing + "}",
                "{\"lines\":" + lines + ",\"first\":{\"memories\":[]},\"second\":" + nothing + "}",
                "{\"lines\":[{\"speaker\":\"third\",\"text\":\"A.\"},{\"speaker\":\"second\",\"text\":\"B.\"}],\"first\":"
                        + nothing + ",\"second\":" + nothing + "}",
                "{\"lines\":[{\"speaker\":\"first\"},{\"speaker\":\"second\",\"text\":\"B.\"}],\"first\":" + nothing
                        + ",\"second\":" + nothing + "}",
                "{\"lines\":[{\"speaker\":\"first\",\"text\":1},{\"speaker\":\"second\",\"text\":\"B.\"}],\"first\":"
                        + nothing + ",\"second\":" + nothing + "}",
                "{\"lines\":[\"A.\",\"B.\"],\"first\":" + nothing + ",\"second\":" + nothing + "}",
                "{\"lines\":[{\"speaker\":\"first\",\"text\":\"A.\"}],\"first\":" + nothing + ",\"second\":" + nothing + "}")) {
            assertThrows(IllegalArgumentException.class, () -> ResidentExchange.fromJson(invalid), invalid);
        }
    }
}
