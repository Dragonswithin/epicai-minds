package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.ConversationRecollection.Meeting;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link Appointments} and the meeting member of the memory request's reply: a
 * meeting is kept only at a place the request offered and when the talk said both the place and
 * the time; its stored line reads back to the same meeting; the newest open one with a player
 * stands until it lapses; a resident with three open elsewhere is offered no places; and a reply's
 * meeting survives the wire form, both parts empty being none. Pure; no model takes part.
 */
final class AppointmentsTest {
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final UUID PLAYER = new UUID(1, 3);
    private static final Instant NOW = Instant.parse("2026-11-15T09:00:00Z");
    private static final List<String> PLACES = List.of("the village bell", "home", "Alba the farmer");
    private int next;

    @Test
    void aMeetingIsKeptOnlyAtAnOfferedPlaceAndWhenTheTalkSaidWhereAndWhen() {
        List<PublishedDialogue> turns = List.of(turn("Shall we meet by the bell at noon tomorrow?",
                "Aye, midday at the bell it is."));
        assertEquals(Optional.of(new Meeting("the village bell", "noon")),
                Appointments.accepted(Optional.of(new Meeting("The Village Bell", "noon")), turns, PLACES),
                "kept under the label as offered");
        assertTrue(Appointments.accepted(Optional.of(new Meeting("the old mill", "noon")), turns, PLACES).isEmpty(),
                "a place not offered");
        assertTrue(Appointments.accepted(Optional.of(new Meeting("home", "noon")), turns, PLACES).isEmpty(),
                "a place nobody spoke of");
        assertTrue(Appointments.accepted(Optional.of(new Meeting("the village bell", "morning")), turns, PLACES)
                .isEmpty(), "a time nobody spoke of");
        assertTrue(Appointments.accepted(Optional.of(new Meeting("the village bell", "noon")), turns, List.of())
                .isEmpty(), "no places offered, as when meetings are off");
        assertThrows(IllegalArgumentException.class, () -> new Meeting("the village bell", "night"));
    }

    @Test
    void theStoredLineReadsBackAndTheNewestOpenMeetingStandsUntilItLapses() {
        Meeting meeting = new Meeting("Alba the farmer", "afternoon");
        assertEquals("We agreed to meet at Alba the farmer in the afternoon.", ai.epic.minds.memory.AppointmentAgreement.line(meeting));
        assertEquals(Optional.of(meeting), ai.epic.minds.memory.AppointmentAgreement.parse(ai.epic.minds.memory.AppointmentAgreement.line(meeting)));
        assertTrue(ai.epic.minds.memory.AppointmentAgreement.parse("We agreed to meet at the bell at midnight.").isEmpty());

        List<ActorMemoryEntry> recalled = List.of(
                stored(PLAYER, ai.epic.minds.memory.AppointmentAgreement.line(meeting), NOW.minusSeconds(60)),
                stored(PLAYER, ai.epic.minds.memory.AppointmentAgreement.line(new Meeting("home", "morning")), NOW.minusSeconds(300)));
        assertEquals(Optional.of(meeting), Appointments.open(recalled, PLAYER, NOW));
        assertTrue(Appointments.open(recalled, PLAYER, NOW.plus(ai.epic.minds.memory.AppointmentAgreement.OPEN_FOR)).isEmpty(), "lapsed");
        assertTrue(Appointments.open(recalled, new UUID(5, 5), NOW).isEmpty(), "another player has none");
        assertEquals("{\"where\":\"Alba the farmer\",\"when\":\"afternoon\"}",
                Appointments.reminder(meeting).toString());
    }

    @Test
    void aResidentWithThreeMeetingsOpenElsewhereIsOfferedNoPlaces() {
        List<ActorMemoryEntry> recalled = List.of(
                stored(new UUID(6, 1), "We agreed to meet at home at noon.", NOW),
                stored(new UUID(6, 2), "We agreed to meet at home at noon.", NOW),
                stored(PLAYER, "We agreed to meet at home at noon.", NOW));
        assertEquals(PLACES, Appointments.placesFor(recalled, PLAYER, PLACES, NOW), "two others and this one");
        List<ActorMemoryEntry> busy = new java.util.ArrayList<>(recalled);
        busy.add(stored(new UUID(6, 3), "We agreed to meet at home at noon.", NOW));
        assertEquals(List.of(), Appointments.placesFor(busy, PLAYER, PLACES, NOW));
        assertEquals(PLACES, Appointments.placesFor(busy, PLAYER, PLACES, NOW.plus(ai.epic.minds.memory.AppointmentAgreement.OPEN_FOR)),
                "lapsed ones do not count");
    }

    @Test
    void aMeetingCrossesTheWireAndBothPartsEmptyAreNone() {
        ConversationRecollection agreed = new ConversationRecollection(List.of(), "", "", List.of(), List.of(),
                Optional.empty(), "", Optional.of(new Meeting("home", "morning")));
        assertEquals(agreed, ConversationRecollection.fromJson(agreed.toJson()));
        assertEquals(Optional.empty(), ConversationRecollection.fromJson(
                "{\"memories\":[],\"opinion\":\"\",\"meeting\":{\"where\":\"\",\"when\":\"\"}}").meeting());
        assertThrows(IllegalArgumentException.class, () -> ConversationRecollection.fromJson(
                "{\"memories\":[],\"opinion\":\"\",\"meeting\":{\"where\":\"home\",\"when\":\"dusk\"}}"));
    }

    private PublishedDialogue turn(String player, String resident) {
        return new PublishedDialogue(new UUID(7, next++), ACTOR, CHARACTER, PLAYER, "Sam", player, resident, NOW);
    }

    private ActorMemoryEntry stored(UUID with, String text, Instant when) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, when), text, when, Optional.of(with),
                Optional.of(ai.epic.minds.memory.AppointmentAgreement.TOPIC), false, java.util.Optional.empty());
    }
}
