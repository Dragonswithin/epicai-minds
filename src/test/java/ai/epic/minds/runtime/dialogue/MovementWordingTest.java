package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.memory.ConversationRecollection.Meeting;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Bounded observed English forms only; no claim of formal or general natural-language validation. */
final class MovementWordingTest {
    @Test
    void offersAndMatchingProposalsNeverCertifyUnqualifiedApproachOrPresentExecution() {
        var menu = menu(ResidentActionPort.Kind.COME_HERE);
        var proposal = proposal("come_here");
        for (String words : List.of("I'll come over in my own time.", "I'll come out to you.",
                "I will walk over to you.", "I'm on my way to you.", "I am coming out to you.")) {
            assertTrue(MovementWording.inspect(words).refused(Optional.empty(), Optional.empty()), words);
            assertTrue(MovementWording.inspect(words).refused(Optional.of(menu), Optional.of(proposal)), words);
        }
    }

    @Test
    void conditionalTryNeedsTheMatchingCurrentOwnerMenuAndProposalButPromisesNoArrival() {
        var claims = MovementWording.inspect("I'll try to come out to you, if I can find a way.");
        assertFalse(claims.unqualified());
        assertTrue(claims.needsCurrentMenu());
        assertFalse(claims.refused(Optional.of(menu(ResidentActionPort.Kind.COME_HERE)), Optional.of(proposal("come_here"))));
        assertTrue(claims.refused(Optional.empty(), Optional.of(proposal("come_here"))));
        assertTrue(claims.refused(Optional.of(menu(ResidentActionPort.Kind.COME_HERE)), Optional.empty()));
        assertTrue(claims.refused(Optional.of(menu(ResidentActionPort.Kind.COME_HERE)), Optional.of(proposal("follow"))));
        assertTrue(claims.refused(Optional.of(menu(ResidentActionPort.Kind.FOLLOW)), Optional.of(proposal("come_here"))));
        assertFalse(MovementWording.inspect("I'll try to follow you.").refused(
                Optional.of(menu(ResidentActionPort.Kind.FOLLOW)), Optional.of(proposal("follow"))));
    }

    @Test
    void unrelatedTalkFigurativeSpeechAndConditionalGoodsDealsKeepTheirOwnRules() {
        for (String words : List.of("I'll come up with a better idea.", "I won't come over.",
                "The rain may come over the hill.", "If you bring the agreed emerald, I can offer two loaves.",
                "I have two emeralds saved.", "I'll be glad to talk.", "I'll try to come over to the village bell.",
                "I'm on my way to the workshop.")) {
            var claims = MovementWording.inspect(words);
            assertFalse(claims.needsCurrentMenu(), words);
            assertFalse(claims.refused(Optional.empty(), Optional.empty()), words);
        }
    }

    @Test
    void aFutureMeetingAtAnOwnerListedPlaceStillPassesTheExistingAppointmentPolicy() {
        String words = "I'll meet you at the village bell at noon.";
        var menu = new ActionMenu(new ResidentActionPort.Offer(Set.of(ResidentActionPort.Kind.GO_TO), Map.of(),
                List.of("the village bell"), Optional.empty()), ActionSenses.NOTHING, Optional.empty(), Optional.empty());
        var proposal = new ProposedAction("go_to", "the village bell", "", List.of(), List.of());
        assertTrue(menu.resolve(proposal) instanceof ActionMenu.Resolution.Request);
        assertFalse(MovementWording.inspect(words).refused(Optional.of(menu), Optional.empty()));
        UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID();
        var turn = new PublishedDialogue(UUID.randomUUID(), actor, character, player, "Interface",
                "Can we meet at the village bell at noon?", words, Instant.EPOCH);
        assertEquals(Optional.of(new Meeting("the village bell", "noon")), Appointments.accepted(
                Optional.of(new Meeting("the village bell", "noon")), List.of(turn), List.of("the village bell")));
    }

    private static ActionMenu menu(ResidentActionPort.Kind kind) {
        return new ActionMenu(new ResidentActionPort.Offer(Set.of(kind), Map.of(), List.of(), Optional.empty()),
                ActionSenses.NOTHING, Optional.empty(), Optional.empty());
    }

    private static ProposedAction proposal(String word) {
        return new ProposedAction(word, "", "", List.of(), List.of());
    }
}
