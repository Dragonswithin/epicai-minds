package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import ai.epic.minds.runtime.budget.SpendTotal;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** Checks that {@link ReplyCodes} explains the codes a player's line can end with and guesses at no other. */
final class ReplyCodesTest {
    private static final ReplyCodes.Meaning UNEXPLAINED = ReplyCodes.of("no_such_code");

    @Test
    void everySpendCapAndWhatATurnStartsWithIsExplained() {
        for (SpendTotal.Scope scope : SpendTotal.Scope.values()) {
            for (String cap : List.of("rate", "day", "month")) {
                String code = "spend_" + scope.name().toLowerCase(Locale.ROOT) + "_" + cap;
                assertNotEquals(UNEXPLAINED, ReplyCodes.of(code), code);
            }
        }
        for (String code : List.of(PlayerDialogueService.OPENED, PlayerDialogueService.SWITCHING, "dialogue_published",
                "spend_pace_tired", "spend_pace_rate", "model_queue_full", "model_transport_failed")) {
            ReplyCodes.Meaning meaning = ReplyCodes.of(code);
            assertNotEquals(UNEXPLAINED, meaning, code);
            assertFalse(meaning.meaning().isBlank() || meaning.remedy().isBlank(), code);
        }
    }

    @Test
    void aReasonOfVillagersThatThisVersionDoesNotKnowReadsAsALeaveAndAnyOtherCodeAsUnexplained() {
        assertEquals(ReplyCodes.of("dialogue_resident_left"), ReplyCodes.of("dialogue_resident_left_new_reason"));
        assertNotEquals(ReplyCodes.of("dialogue_resident_left"), ReplyCodes.of("dialogue_resident_left_day_over"));
        assertEquals("No explanation is recorded for this code.", UNEXPLAINED.meaning());
    }
}
