package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.event.CoreEventDetail;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Gift-window eligibility from real published receipts; no items, window, provider or physical actor is fabricated. */
final class GiftOpeningPolicyTest {
    private final UUID turn = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), "Visitor", "Opal");

    private PublishedDialogue receipt(String line, String reply, boolean playerSpoke) {
        return new PublishedDialogue(turn, target.actorId(), target.characterId(), target.playerId(), "Visitor",
                line, reply, Instant.parse("2026-11-17T20:00:00Z"), playerSpoke);
    }

    @Test void explicitCurrentGiftStatementsPermitOnlyAnOpeningForThatSameSpeakerAndTurn() {
        for (String line : List.of("I want to give you a gift.", "I'd like to give you some food.",
                "May I give you a present?", "Let me give you this bread.", "I have a gift for you.",
                "I brought you a gift.", "Please, I would like to offer you something for free.")) {
            var request = GiftOpeningPolicy.from(receipt(line, "The window may be opened.", true), target).orElseThrow();
            assertTrue(request.mayOpenFor(target.playerId(), target, Optional.of(turn)));
        }
    }

    @Test void aGreetingToThisResidentCanIntroduceTheSpeakersGift() {
        for (String line : List.of("Hi Opal I have a gift for you.", "Hello, Opal. I brought you a gift!")) {
            var request = GiftOpeningPolicy.from(receipt(line, "Hello.", true), target).orElseThrow();
            assertTrue(request.mayOpenFor(target.playerId(), target, Optional.of(turn)));
        }
        for (String line : List.of("Hi Alice I have a gift for you.", "Hi Opaline I have a gift for you.",
                "Opal said I have a gift for you.", "Hi Opal, I won't give you this bread.")) {
            assertTrue(GiftOpeningPolicy.from(receipt(line, "Hello.", true), target).isEmpty(), line);
        }
    }

    @Test void modelRequestsMemoriesPastGiftsAndUnaskedDirectionsCannotCreateGiftIntent() {
        assertTrue(GiftOpeningPolicy.from(receipt("Hello.", "I will open a gift window for you.", true), target).isEmpty());
        assertTrue(GiftOpeningPolicy.from(receipt("I want to give you a gift.", "Hello.", false), target).isEmpty());
        assertTrue(GiftOpeningPolicy.from(receipt("I gave you a gift yesterday.", "Thank you.", true), target).isEmpty());
        assertTrue(GiftOpeningPolicy.from(receipt("You remember that I wanted to give you a gift.", "Hello.", true), target).isEmpty());
    }

    @Test void otherSharedParticipantOrAnotherResidentCannotBorrowTheCurrentSpeakersLine() {
        var other = new DialogueTarget(target.actorId(), target.characterId(), target.entityId(), UUID.randomUUID(), "Other", "Opal");
        assertTrue(GiftOpeningPolicy.from(receipt("I want to give you a gift.", "Thank you.", true), other).isEmpty());
        var differentResident = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                target.playerId(), "Visitor", "Louisa");
        assertTrue(GiftOpeningPolicy.from(receipt("I want to give you a gift.", "Thank you.", true), differentResident).isEmpty());
    }

    @Test void retiredTurnReplacementBodyCharacterAndRequestedThirdPlayerInvalidateTheOpening() {
        var request = GiftOpeningPolicy.from(receipt("I want to give you a gift.", "Thank you.", true), target).orElseThrow();
        assertFalse(request.mayOpenFor(UUID.randomUUID(), target, Optional.of(turn)));
        assertFalse(request.mayOpenFor(target.playerId(), target, Optional.empty()));
        assertFalse(request.mayOpenFor(target.playerId(), target, Optional.of(UUID.randomUUID())));
        var newBody = new DialogueTarget(target.actorId(), target.characterId(), UUID.randomUUID(), target.playerId(), "Visitor", "Opal");
        assertFalse(request.mayOpenFor(target.playerId(), newBody, Optional.of(turn)));
        var newCharacter = new DialogueTarget(target.actorId(), UUID.randomUUID(), target.entityId(), target.playerId(), "Visitor", "Opal");
        assertFalse(request.mayOpenFor(target.playerId(), newCharacter, Optional.of(turn)));
    }

    @Test void kensPlainGiftLinesToVanceOpenTheWindow() {
        // Modded01, 2026-12-06: each drew a trade clarification instead of the gift window.
        for (String line : List.of("that's what I'm here for I do have a stone hoe to give you.",
                "oh then you can have the hoe", "no it's a gift", "It's a gift for you.", "You can keep it.")) {
            assertTrue(GiftOpeningPolicy.from(receipt(line, "Thank you.", true), target).isPresent(), line);
        }
    }

    @Test void plainGiftWordingWithTermsOrRefusalIsStillNotAGift() {
        for (String line : List.of("I have a stone hoe to give you for 2 emeralds.", "You can have the hoe if you pay.",
                "You can have it in return for bread.", "I don't have a hoe for you.", "No, you can't have the hoe.",
                "It's a gift for 3 diamonds.")) {
            assertTrue(GiftOpeningPolicy.from(receipt(line, "Hello.", true), target).isEmpty(), line);
        }
    }

    @Test void negativeBarterReportedAndReverseDirectionWordingIsNotAnExplicitFreeGiftRequest() {
        for (String line : List.of("I don't want to give you a gift.", "I want to give you this bread if you pay.",
                "I want you to give me a gift.", "Can you give me a gift?", "She said I want to give you a gift.",
                "I want to give you my name.", "A gift for someone else.", "I want to give you a gift unless you refuse.")) {
            assertTrue(GiftOpeningPolicy.from(receipt(line, "Hello.", true), target).isEmpty(), line);
        }
    }

    @Test void sneakUseTakesGiftPrecedenceEvenWithoutAnExistingConversationAndPlainUseAlwaysTalks() {
        assertEquals(GiftOpeningPolicy.Gesture.GIFT_WINDOW,
                GiftOpeningPolicy.gesture(CoreEventDetail.InteractionAction.USE, true));
        assertEquals(GiftOpeningPolicy.Gesture.TALK,
                GiftOpeningPolicy.gesture(CoreEventDetail.InteractionAction.USE, false));
        assertEquals(GiftOpeningPolicy.Gesture.IGNORE,
                GiftOpeningPolicy.gesture(CoreEventDetail.InteractionAction.ATTACK, true));
        assertEquals(GiftOpeningPolicy.Gesture.IGNORE, GiftOpeningPolicy.gesture(null, true));
    }
}
