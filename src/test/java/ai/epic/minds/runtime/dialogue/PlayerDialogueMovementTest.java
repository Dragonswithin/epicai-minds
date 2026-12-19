package ai.epic.minds.runtime.dialogue;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.PlayerDialoguePort.Presence;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Checks when a published reply can submit or cancel a movement request.
 * The fixture controls the resident menu and completes generation manually.
 */
final class PlayerDialogueMovementTest extends DialogueActionFixture {
    @Test
    void theModelIsOfferedTheMenuAndItsProposalIsCarriedOutAfterTheReplyIsSpoken() {
        turn("Come with me", "follow");

        LanguageModelRequest request = requests.getFirst();
        assertTrue(request.actions());
        assertTrue(request.context().contains("\"you_can_do\""));
        assertTrue(request.setting().contains("\"your_village\":{\"you_are\":\"in your village\",\"places\":"
                + "[{\"what\":\"the village bell\",\"paces_away\":20,\"toward\":\"the north\"}]}"));
        assertTrue(request.instruction().contains("by setting \"action\""));
        assertEquals(List.of("published Lead on.", "submitted FOLLOW"), order);
        assertEquals(1, port.submitted.size());

        turn("Thanks", null);
        assertTrue(requests.get(1).context().contains("\"owner_request_in_progress\":{\"intent\":\"following them\""));
        assertEquals(1, port.submitted.size(), "a reply that only speaks asks for nothing");
    }

    @Test
    void anOfferedMatchingMovementRequestStillCannotCertifyAPathBeforeSubmission() {
        var turn = service.say(player, entity, "Can you come out to me?");
        drainActionCallbacks();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "I'll come out to you.",
                Optional.of(new ProposedAction("come_here", "", "", List.of(), List.of()))));
        drainActionCallbacks();
        assertEquals("dialogue_movement_unconfirmed", turn.join().reason());
        assertTrue(order.isEmpty(), "Neither publication nor owner submission precedes truthful wording");
        assertTrue(port.submitted.isEmpty());
        assertEquals(1, generations.size());
    }

    @Test
    void aConditionalTryUsesTheCurrentMatchingMenuAndAcceptedRequestStillIsNotExecution() {
        var turn = service.say(player, entity, "Can you come out to me?");
        drainActionCallbacks();
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(),
                "I'll try to come out to you, if I can find a way.",
                Optional.of(new ProposedAction("come_here", "", "", List.of(), List.of()))));
        drainActionCallbacks();
        assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
        assertEquals(1, port.submitted.size());
        var next = service.say(player, entity, "Are you coming?");
        drainActionCallbacks();
        assertTrue(requests.get(1).context().contains("owner_request_in_progress"));
        assertFalse(requests.get(1).context().contains("you_are_doing_for_them"));
        generations.get(1).complete(LanguageModelResult.completed(requests.get(1), "I'm on my way to you."));
        drainActionCallbacks();
        assertEquals("dialogue_movement_unconfirmed", next.join().reason());
        assertEquals(1, port.submitted.size(), "No replacement or extra owner request");
        assertTrue(port.cancelled.isEmpty(), "Refusing words does not cancel already accepted physical work");
    }

    @Test
    void aConditionalTryIsRefusedIfTheMatchingOwnerOfferChangesDuringGeneration() {
        var turn = service.say(player, entity, "Can you come out to me?");
        drainActionCallbacks();
        port.available.remove(Kind.COME_HERE);
        generations.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "I'll try to come over.",
                Optional.of(new ProposedAction("come_here", "", "", List.of(), List.of()))));
        drainActionCallbacks();
        assertEquals("dialogue_movement_unconfirmed", turn.join().reason());
        assertTrue(order.isEmpty());
        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void anUnpublishedReplyActsOnNothing() {
        publishes = false;

        turn("Come with me", "follow");

        assertTrue(port.submitted.isEmpty());
    }

    @Test
    void aFollowerFallingBehindDoesNotEndTheTalkButTheEndOfTheTalkEndsTheFollowing() {
        turn("Come with me", "follow");
        presence = Presence.OUT_OF_RANGE;
        service.sweep();
        assertEquals(Optional.of(entity), service.partner(player), "the resident is on its way to the player");

        port.end(false, "player_lost");
        service.sweep();
        assertEquals("Bob stopped following you (too far apart).", notices.getFirst());
        service.sweep();
        assertTrue(service.partner(player).isEmpty());

        presence = Presence.PRESENT;
        turn("Follow me again", "follow");
        service.end(player);
        assertEquals(1, port.cancelled.size(), "ending the talk ends the following");
    }

    private void turn(String input, String action) {
        int index = generations.size();
        service.say(player, entity, input);
        drainActionCallbacks();
        generations.get(index).complete(LanguageModelResult.completed(requests.get(index),
                action == null ? "Gladly." : "Lead on.",
                Optional.ofNullable(action).map(word -> new ProposedAction(word, "", "", List.of(), List.of()))));
        drainActionCallbacks();
    }

}
