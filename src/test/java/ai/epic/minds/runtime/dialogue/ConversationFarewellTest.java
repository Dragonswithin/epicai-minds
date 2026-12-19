package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Offline checks of the pure goodbye phrase policy; a false match would cut a talk short. */
final class ConversationFarewellTest {
    @Test
    void wholeFarewellsCountWithFillersAndTheResidentsName() {
        for (String message : List.of("goodbye", "Good bye!", "bye", "Bye-bye.", "bye bye", "Farewell", "take care",
                "So long", "good night", "goodnight, Bob", "see you", "See ya later!", "see you tomorrow",
                "Ok, bye", "okay bye", "thanks, bye!", "Thank you. Goodbye", "Goodbye Bob", "Goodbye, Bob!",
                "bye for now", "Nice talking. See you around.", "Bye Old Tom")) {
            assertTrue(ConversationFarewell.isFarewell(message, message.contains("Tom") ? "Old Tom" : "Bob"), message);
        }
    }

    @Test
    void farewellWordsInsideOtherTalkDoNotEndTheConversation() {
        for (String message : List.of("What does goodbye mean?", "Did you say goodbye to her", "Goodbye?",
                "goodbye, wait, one more thing", "Bye. Actually, what do you sell", "bye the way, nice hat",
                "so long as you pay", "I will see you do it", "Take care of the wheat", "good night?",
                "Bob", "hello", "...", "see you later?")) {
            assertFalse(ConversationFarewell.isFarewell(message, "Bob"), message);
        }
    }
}
