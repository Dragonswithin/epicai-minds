package ai.epic.minds.runtime.dialogue;

import java.util.Map;

/**
 * Says in plain words what a stable code means that a talk, a model request or a spend check ended
 * with, and what lets the next try succeed.
 *
 * <p>The codes are those {@link DialogueTurnResult} carries and the server log prints; their owners
 * are {@link PlayerDialogueService}, {@link ConversationAdmission} and {@link DialogueTurns}, the
 * language-model package and the spend budget. {@link ReplyDiagnosis} and the AI tools read this
 * table. A code that is missing here is reported as unexplained rather than guessed at. Pure; the
 * texts hold no player's words.
 */
public final class ReplyCodes {
    /**
     * One code in plain words.
     *
     * @param meaning what happened
     * @param remedy what lets the next try succeed
     */
    public record Meaning(String meaning, String remedy) {
    }

    private static final Meaning UNKNOWN = new Meaning("No explanation is recorded for this code.",
            "Look for the code in the server log and in the EpicAI-Minds sources.");
    private static final String AGAIN = "Nothing needs changing; the player can say it again.";
    private static final Map<String, Meaning> CODES = Map.ofEntries(
            code("dialogue_opened", "The conversation opened; the player had said nothing yet.",
                    "The player types a line in chat, within dialogue.idle-timeout-seconds."),
            code("dialogue_switching", "The player turned to another resident and the switch waits for the reply being written.",
                    "Wait for that reply; the new conversation then opens by itself."),
            code("dialogue_switch_replaced", "The player turned to yet another resident before this line was taken up.",
                    "Say the line to the resident the conversation is with now."),
            code("dialogue_published", "The resident's reply was shown.", "Nothing."),
            code("dialogue_disabled", "Dialogue is switched off.", "Set dialogue.enabled: true and restart the server."),
            code("dialogue_closed", "The plugin was shutting down.", "Try again once the server runs."),
            code("dialogue_not_open", "The line came before the player had opened a conversation.",
                    "Right-click the resident, or use /reply <resident name>, and then type."),
            code("dialogue_input_invalid", "The line was empty, too long or not plain text.", "Type a shorter, plain line."),
            code("dialogue_input_filtered_empty", "Nothing was left of the line once unsupported characters were removed.",
                    "Type ordinary letters."),
            code("dialogue_target_unavailable", "The player and the resident could not talk at that moment: too far apart, out "
                    + "of sight, offline, without permission, or the resident's body was not there.",
                    "The checks of this answer name the rule that stands in the way now."),
            code("dialogue_target_changed", "The player or the resident had moved out of reach, or the resident had been replaced, "
                    + "before the reply was asked for.", "Stand near the resident and say it again."),
            code("dialogue_resident_changed", "The resident was replaced, renamed or lost to EpicAI-Villagers during the talk.",
                    "Open a new conversation with the resident who is there now."),
            code("dialogue_turn_pending", "The player's previous line was still being answered.", "Wait for that reply."),
            code("dialogue_turn_capacity", "Too many lines were being answered on the server at once.",
                    "Wait a few seconds, or raise dialogue.max-pending-turns."),
            code("dialogue_session_capacity", "Too many players were in conversations at once.",
                    "Wait until one ends, or raise dialogue.max-sessions."),
            code("dialogue_actor_in_use", "The resident was already talking with as many players as it may.",
                    "Wait until that talk ends, or raise dialogue.max-players-per-resident."),
            code("dialogue_resident_leaving", "The resident was saying goodbye.", "Wait a moment and open a new conversation."),
            code("dialogue_resident_busy", "EpicAI-Villagers could not let the resident stop what it was doing.",
                    "Wait until it is free, for example after a raid or an errand."),
            code("dialogue_resident_left", "EpicAI-Villagers had just ended the resident's talk for a reason of its own.",
                    "Wait about a minute and try again."),
            code("dialogue_resident_left_day_over", "It was the resident's time to sleep.",
                    "Come back in its waking hours; a night guard sleeps by day."),
            code("dialogue_resident_left_village_alarmed", "The resident's village was alarmed, by a raid or a threat.",
                    "Wait until the alarm is over."),
            code("dialogue_resident_left_threat_flight", "The resident was fleeing from a threat.", "Wait until it is safe."),
            code("dialogue_encounter_requires_join", "The resident was in a talk with another resident that had no room, or that a "
                    + "chat line alone cannot join.", "Right-click one of the two to join, or wait until they have finished."),
            code("dialogue_encounter_ended", "The talk between two residents that the player had joined was over.",
                    "Open a new conversation."),
            code("dialogue_binding_unavailable", "The resident's memory could not be attached: EpicAI-Villagers named no current "
                    + "character, or memory.max-actors was reached.", "Check the server log and memory.max-actors."),
            code("dialogue_recall_unavailable", "The resident's memories could not be read from the database.",
                    "Check that the database runs; the status operation shows the last failure."),
            code("dialogue_generation_unavailable", "The reply was never asked for or came back unusable: no provider is selected, "
                    + "inference.max-pending-requests was reached, or the request could not be made.",
                    "Check inference.mode and the request queue in the status operation."),
            code("dialogue_reply_out_of_character", "The model's reply was withheld because it broke the resident's role or "
                    + "named a wrong price.", AGAIN),
            code("dialogue_approach_unconfirmed", "The model's reply was withheld because it described the player's arrival wrongly.", AGAIN),
            code("dialogue_movement_unconfirmed", "The model's reply was withheld because it promised a walk nobody confirmed.", AGAIN),
            code("dialogue_prices_changed", "The model's reply was withheld because a price in it had changed meanwhile.", AGAIN),
            code("dialogue_merchant_unavailable", "The model's reply was withheld because the resident could no longer trade.",
                    "Try again while the resident carries or stocks goods."),
            code("dialogue_merchant_terms_unconfirmed", "The model's reply was withheld because its offer did not match the shop's terms.", AGAIN),
            code("dialogue_publication_rejected", "The reply was written but could not be shown: the player or the resident had gone, "
                    + "moved out of hearing or lost permission.", "Stay within dialogue.hearing-radius-blocks until the reply comes."),
            code("dialogue_session_ended", "The conversation ended before the reply was ready.", "Open it again and stay near."),
            code("dialogue_session_cleanup_failed", "The player's earlier conversation could not be closed.", "Try again; check the server log."),
            code("dialogue_cancelled", "The turn was cancelled before the reply was ready.", AGAIN),
            code("dialogue_continuation_unavailable", "The plugin failed while it worked on the reply.", "Check the server log."),
            code("dialogue_dispatch_unavailable", "The server took no more work for the reply, as while it shuts down.",
                    "Try again once the server runs."),
            code("dialogue_failed", "The plugin failed while it worked on the line.", "Check the server log."),
            code("model_queue_full", "Every place at the provider and every waiting place was taken.",
                    "Wait a few seconds, or raise the provider's max-concurrent-requests or queue-capacity."),
            code("model_busy", "The provider said it was overloaded or rate-limited this account.", "Wait a minute and try again."),
            code("model_deadline_exceeded", "No reply came within the provider's time limit, waiting time included.",
                    "Try again; if it stays so, check the connection and the provider's timeout settings."),
            code("model_transport_failed", "The provider could not be reached, or the connection broke.",
                    "Check the internet connection, or that the local model server runs."),
            code("model_authentication_failed", "The provider refused the API key.",
                    "Set a valid key in the server's environment and restart."),
            code("model_credit_exhausted", "The provider account has no credit left.", "Add credit to the provider account."),
            code("model_http_error", "The provider answered with an error.", "Check the provider's status page and the model name."),
            code("model_invalid_response", "The provider's reply did not have the agreed form.", AGAIN),
            code("model_output_truncated", "The reply was cut off at the length limit.", AGAIN),
            code("model_refused", "The model declined to answer the line.", "Say it another way."),
            code("model_closed", "The provider connection was closed, as while the server shuts down.", "Try again once the server runs."),
            code("smoke_allowance_exhausted", "The test allowance of one paid request was already used.",
                    "Remove the test run id from the configuration and restart, or start a new test run."),
            code("smoke_allowance_unconfirmed", "The test allowance could not be confirmed in the database.", "Check that the database runs."),
            code("smoke_allowance_busy", "Too many requests waited for the test allowance.", "Wait a few seconds."),
            code("spend_player_rate", "The player reached the cap of requests a minute.", "Wait up to a minute."),
            code("spend_player_day", "The player's spend reached the daily cap.", "Wait for the next UTC day, or raise budget.player.daily-usd."),
            code("spend_player_month", "The player's spend reached the monthly cap.",
                    "Wait for the next calendar month (UTC), or raise budget.player.monthly-usd."),
            code("spend_actor_rate", "The resident reached the cap of requests a minute.", "Wait up to a minute."),
            code("spend_actor_day", "The resident's spend reached the daily cap.", "Wait for the next UTC day, or raise budget.actor.daily-usd."),
            code("spend_actor_month", "The resident's spend reached the monthly cap.",
                    "Wait for the next calendar month (UTC), or raise budget.actor.monthly-usd."),
            code("spend_server_rate", "The server reached the cap of requests a minute.", "Wait up to a minute."),
            code("spend_server_day", "The server's spend reached the daily cap.", "Wait for the next UTC day, or raise budget.server.daily-usd."),
            code("spend_server_month", "The server's spend reached the monthly cap.",
                    "Wait for the next calendar month (UTC), or raise budget.server.monthly-usd."),
            code("spend_pace_rate", "Spending runs ahead of the month, so each player's requests a minute are halved.", "Wait up to a minute."),
            code("spend_pace_tired", "Today's share of the month's budget is spent, for the server or for this player.",
                    "Wait for the next UTC day, or raise budget.pacing.monthly-usd."),
            code("spend_estimate_unavailable", "The cost of the request could not be estimated, so it was not sent.", "Check the server log."));

    private ReplyCodes() {
    }

    /** What a code means; a code this table does not hold reads as unexplained. */
    public static Meaning of(String code) {
        Meaning found = CODES.get(code);
        if (found == null && code.startsWith("dialogue_resident_left_")) {
            found = CODES.get("dialogue_resident_left"); // Villagers may name a reason this version does not know.
        }
        return found == null ? UNKNOWN : found;
    }

    private static Map.Entry<String, Meaning> code(String code, String meaning, String remedy) {
        return Map.entry(code, new Meaning(meaning, remedy));
    }
}
