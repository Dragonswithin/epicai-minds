package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Exercises captured visitor pose, ambient warnings, ordinary invitation and explicit dialogue through publication. */
final class PlayerApproachWordingTest extends PlayerDialogueTestFixture {
    @Test
    void ordinaryInvitationKeepsElsasGreetingWithoutInventingHowTheVisitorArrived() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Oh, hello there, traveller. You gave me a start, standing so quiet like that. Is there something you need from me, or have you just come to look?");
        assertEquals(List.of("Oh, hello there, traveller. Is there something you need from me, or have you just come to look?"), port.sent);
        assertEquals("[A visitor is nearby and looking your way.]", requests.getFirst().input());
        assertFalse(service.partner(player).isPresent());
        assertEquals(1, generations.size());
    }

    @ParameterizedTest
    @ValueSource(strings={"Don't sneak up on people like that!", "You nearly made me jump!", "You gave me a fright."})
    void successiveOrdinaryGreetingsNeedNoStartleStory(String claim) {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP); drain();
        complete(0, "Hello. " + claim);
        assertEquals(List.of("Hello."), port.sent);
        assertEquals(1, generations.size());
    }

    @ParameterizedTest
    @CsvSource(delimiter='|', value={
            "Morning.|Don't sneak up on me! Good morning.|Good morning.",
            "Morning.|You startled me. What's on your mind?|What's on your mind?",
            "I didn't sneak up on you.|You snuck up on me. Hello.|Hello.",
            "A skeleton was here.|A skeleton snuck up on me.|A skeleton snuck up on me.",
            "I did sneak up on you.|You snuck up on me.|You snuck up on me.",
            "Should I avoid the guards?|Don't sneak around the guards.|Don't sneak around the guards.",
            "Morning.|You're crouching. Welcome.|Welcome."})
    void ordinaryRightClickRetainsOnlyGroundedDialogue(String input, String generated, String expected) {
        service.open(player, entity);
        assertTrue(generations.isEmpty());
        service.say(player, entity, input); drain();
        complete(0, generated);
        assertEquals(List.of(expected), port.sent);
        assertEquals(1, generations.size());
    }

    @ParameterizedTest
    @CsvSource(delimiter='|', value={
            FirstWords.NIGHT + "|It is getting dark. Let us get inside.",
            FirstWords.DANGER + "|There are monsters beyond the fence. Stay close."})
    void ambientWarningKeepsItsObservedCauseWithoutInventingHowTheVisitorArrived(String warning, String grounded) {
        enableProactiveHold();
        service.speakFirst(player, entity, warning); drain();
        assertEquals(warning, requests.getFirst().input());
        complete(0, "You gave me a start, standing so quiet like that. " + grounded);
        assertEquals(List.of(grounded), port.sent);
        assertFalse(service.partner(player).isPresent());
        assertEquals(1, generations.size());
    }

    @Test
    void warningKeepsVisibleCrouchAndNearbyDangerWithoutInferringStealth() {
        port.crouching = true;
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.DANGER); drain();
        assertTrue(requests.getFirst().context().contains("you_see_the_visitor_crouching"));
        complete(0, "You're crouching. Don't sneak up on me! Watch for that spider.");
        assertEquals(List.of("You're crouching. Watch for that spider."), port.sent);
        assertEquals(1, generations.size());
    }

    @Test
    void aPlayerWhoActuallyStruckTheResidentCanStillFrightenThem() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.STRUCK); drain();
        assertEquals(FirstWords.STRUCK, requests.getFirst().input());
        complete(0, "You scared me. Stop hitting me!");
        assertEquals(List.of("You scared me. Stop hitting me!"), port.sent);
        assertEquals(1, generations.size());
    }

    @Test
    void visibleCrouchGroundsPostureWithoutClaimingIntent() {
        port.crouching = true;
        service.open(player, entity);
        service.say(player, entity, "Hello."); drain();
        assertTrue(requests.getFirst().context().contains("you_see_the_visitor_crouching"));
        complete(0, "You're crouching. You gave me a start. Good morning.");
        assertEquals(List.of("You're crouching. Good morning."), port.sent);
    }

    @Test
    void entirelyUnsupportedGreetingIsDroppedWithoutAnotherRequest() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP); drain();
        complete(0, "I didn't hear you coming.");
        assertTrue(port.sent.isEmpty());
        assertFalse(service.inConversation(player));
        assertEquals(1, generations.size());
    }
}
