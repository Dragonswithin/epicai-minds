package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Checks what a conversation leaves, memories and an opinion, and the wire form a provider's
 * reply and its caller share: what round-trips, and every shape that must be refused rather than
 * repaired. Pure values only; no model, storage or clock takes part.
 */
final class ConversationRecollectionTest {
    private static final String ONE = "{\"text\":\"A.\",\"topic\":\"other\",\"confidential\":false}";

    @Test
    void theWireFormRoundTripsInOrderAndBothPartsMayBeEmpty() {
        ConversationRecollection kept = new ConversationRecollection(
                List.of(new ConversationMemory("Sam said \"hush\".", "personal", true),
                        new ConversationMemory("I agreed to sell bread.", "trade", false)),
                "  Sam deals fairly.  ");

        String json = kept.toJson();

        assertEquals("{\"memories\":[{\"text\":\"Sam said \\\"hush\\\".\",\"topic\":\"personal\",\"confidential\":true},"
                + "{\"text\":\"I agreed to sell bread.\",\"topic\":\"trade\",\"confidential\":false}],"
                + "\"opinion\":\"Sam deals fairly.\"}", json);
        assertEquals(kept, ConversationRecollection.fromJson(json));
        assertEquals("Sam deals fairly.", kept.opinion());
        assertEquals(ConversationRecollection.NOTHING, ConversationRecollection.fromJson("{\"memories\":[],\"opinion\":\"\"}"));
        assertEquals("{\"memories\":[],\"opinion\":\"\"}", ConversationRecollection.NOTHING.toJson());
    }

    @Test
    void theNameAPlayerGaveTravelsOnlyWhenOneWasGivenAndIsOneBoundedPlainLine() {
        ConversationRecollection named = new ConversationRecollection(List.of(), "", "  Garrick  ");
        assertEquals("Garrick", named.name());
        assertEquals("{\"memories\":[],\"opinion\":\"\",\"name\":\"Garrick\"}", named.toJson());
        assertEquals(named, ConversationRecollection.fromJson(named.toJson()));
        assertEquals("", ConversationRecollection.fromJson("{\"memories\":[],\"opinion\":\"\",\"name\":\"\"}").name());
        assertEquals("", new ConversationRecollection(List.of(), "A fair dealer.").name());
        for (String name : List.of("x".repeat(41), "two\nlines")) {
            assertThrows(IllegalArgumentException.class, () -> new ConversationRecollection(List.of(), "", name));
        }
        for (String invalid : List.of("{\"memories\":[],\"opinion\":\"\",\"name\":7}",
                "{\"memories\":[],\"opinion\":\"\",\"nickname\":\"Bob\"}", "{\"memories\":[],\"name\":\"Bob\"}")) {
            assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(invalid));
        }
        assertEquals("name", ConversationRecollection.NAME);
    }

    @Test
    void viewsOfOthersTravelWhenThereAreAnyAndEachIsANameAndOneBoundedSentence() {
        ConversationRecollection.View view = new ConversationRecollection.View(" Hilda ", " Garrick says Hilda cheats. ");
        ConversationRecollection held = new ConversationRecollection(List.of(), "", "", List.of(view));
        assertEquals("Hilda", view.of());
        assertEquals("{\"memories\":[],\"opinion\":\"\",\"views\":[{\"of\":\"Hilda\",\"opinion\":\"Garrick says Hilda cheats.\"}]}",
                held.toJson());
        assertEquals(held, ConversationRecollection.fromJson(held.toJson()));
        assertEquals(List.of(), ConversationRecollection.fromJson("{\"memories\":[],\"opinion\":\"\",\"views\":[]}").views());
        assertThrows(IllegalArgumentException.class, () -> new ConversationRecollection(List.of(), "", "",
                List.of(view, view, view)));
        for (String[] bad : new String[][] {{"", "x"}, {"Hilda", ""}, {"x".repeat(41), "x"}, {"Hilda", "x".repeat(241)},
                {"Hilda", "two\nlines"}}) {
            assertThrows(IllegalArgumentException.class, () -> new ConversationRecollection.View(bad[0], bad[1]));
        }
        for (String invalid : List.of("{\"memories\":[],\"opinion\":\"\",\"views\":{}}",
                "{\"memories\":[],\"opinion\":\"\",\"views\":[{\"of\":\"Hilda\"}]}",
                "{\"memories\":[],\"opinion\":\"\",\"views\":[{\"of\":\"Hilda\",\"opinion\":\"x\",\"why\":\"y\"}]}")) {
            assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(invalid));
        }
        assertEquals("repute", ConversationRecollection.REPUTE);
    }

    @Test
    void aRegardTravelsAsOneOfItsWordsAndAnEmptyOneIsNone() {
        ConversationRecollection held = new ConversationRecollection(List.of(), "A fair dealer.", "", List.of(),
                List.of(), java.util.Optional.of(ConversationRecollection.Regard.LIKED));
        assertEquals("{\"memories\":[],\"opinion\":\"A fair dealer.\",\"regard\":\"liked\"}", held.toJson());
        assertEquals(held, ConversationRecollection.fromJson(held.toJson()));
        assertEquals(java.util.Optional.empty(), ConversationRecollection.fromJson(
                "{\"memories\":[],\"opinion\":\"\",\"regard\":\"\"}").regard());
        assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(
                "{\"memories\":[],\"opinion\":\"\",\"regard\":\"beloved\"}"));
        assertEquals(java.util.Optional.of(ConversationRecollection.Regard.ENEMY),
                ConversationRecollection.Regard.of("enemy"));
    }

    @Test
    void aSettledPromiseTravelsAsItsIdAndOutcomeAndNothingElse() {
        ConversationRecollection held = new ConversationRecollection(List.of(), "", "", List.of(),
                List.of(new ConversationRecollection.Settled("p2", false)));
        assertEquals("{\"memories\":[],\"opinion\":\"\",\"settled\":[{\"promise\":\"p2\",\"outcome\":\"dropped\"}]}",
                held.toJson());
        assertEquals(held, ConversationRecollection.fromJson(held.toJson()));
        assertEquals(1, held.settled().getFirst().index());
        assertEquals(List.of(), ConversationRecollection.fromJson("{\"memories\":[],\"opinion\":\"\"}").settled());
        for (String invalid : List.of("{\"memories\":[],\"opinion\":\"\",\"settled\":{}}",
                "{\"memories\":[],\"opinion\":\"\",\"settled\":[{\"promise\":\"p1\",\"outcome\":\"maybe\"}]}",
                "{\"memories\":[],\"opinion\":\"\",\"settled\":[{\"promise\":\"Sam's wheat\",\"outcome\":\"kept\"}]}",
                "{\"memories\":[],\"opinion\":\"\",\"settled\":[{\"promise\":\"p1\",\"outcome\":\"kept\"},"
                        + "{\"promise\":\"p1\",\"outcome\":\"dropped\"}]}")) {
            assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(invalid));
        }
    }

    @Test
    void anOpinionIsOneBoundedPlainLineAndNoModelCanGiveAMemoryItsTopic() {
        assertEquals(240, new ConversationRecollection(List.of(), "x".repeat(240)).opinion().length());
        for (String opinion : List.of("x".repeat(241), "two\nlines", "bad\u2028break")) {
            assertThrows(IllegalArgumentException.class, () -> new ConversationRecollection(List.of(), opinion));
        }
        assertThrows(NullPointerException.class, () -> new ConversationRecollection(List.of(), null));
        assertFalse(ConversationMemory.TOPICS.contains(ConversationRecollection.OPINION));
        assertThrows(IllegalArgumentException.class,
                () -> new ConversationMemory("Sam is a rogue.", ConversationRecollection.OPINION, false));
    }

    @Test
    void anyOtherShapeIsRefusedNotRepaired() {
        for (String invalid : List.of("", "not json", "null", "[]", "{}", "{\"memories\":[]}", "{\"opinion\":\"\"}",
                "{\"memories\":{},\"opinion\":\"\"}",
                "{\"memories\":[],\"opinion\":null}",
                "{\"memories\":[],\"opinion\":3}",
                "{\"memories\":[],\"opinion\":\"\",\"extra\":1}",
                "{\"memories\":[" + String.join(",", ONE, ONE, ONE, ONE) + "],\"opinion\":\"\"}",
                "{\"memories\":[\"text\"],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"other\"}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"other\",\"confidential\":false,\"why\":\"x\"}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":1,\"topic\":\"other\",\"confidential\":false}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":null,\"topic\":\"other\",\"confidential\":false}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"other\",\"confidential\":\"no\"}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"other\",\"confidential\":null}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"secrets\",\"confidential\":false}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"A.\",\"topic\":\"opinion\",\"confidential\":false}],\"opinion\":\"\"}",
                "{\"memories\":[{\"text\":\"" + "x".repeat(241) + "\",\"topic\":\"other\",\"confidential\":false}],\"opinion\":\"\"}",
                "{\"memories\":[],\"opinion\":\"" + "x".repeat(241) + "\"}")) {
            assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(invalid), invalid);
        }
    }
}
