package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Exercises the opt-in boundary, renewable resident engagement and the effects of accepting or ignoring invitations. */
final class PlayerDialogueInvitationsTest extends PlayerDialogueTestFixture {
    @Test
    void explicitClickAnnouncesOnlyTheFirstAdmissionForThatPlayerAndResident() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(List.of(player), port.starts.stream().map(DialogueTarget::playerId).toList());
        assertEquals(List.of(entity), port.starts.stream().map(DialogueTarget::entityId).toList());
        assertTrue(port.sent.isEmpty());
        assertTrue(port.privateReplies.isEmpty());
        assertTrue(requests.isEmpty());

        port.available = false;
        assertEquals("dialogue_target_unavailable", service.open(UUID.randomUUID(), entity));
        assertEquals(1, port.starts.size());
    }

    @Test
    void anAmbientInvitationOnlyAnnouncesAStartWhenThePlayerAcceptsIt() {
        var transcript = new java.util.ArrayList<ai.epic.minds.runtime.review.ConversationEntry>();
        enableProactiveHold();
        service.recordConversations(transcript::add);
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, "[A visitor came up.]"));
        drain();
        complete(0, "Hello, traveller.");
        assertTrue(port.starts.isEmpty());
        assertEquals(List.of("Hello, traveller."), port.privateReplies);
        assertEquals(1, transcript.size());
        assertEquals("invitation", transcript.getFirst().turnType());
        assertEquals("Hello, traveller.", transcript.getFirst().text());
        assertTrue(service.chatFocus(player).isEmpty());
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(List.of(player), port.starts.stream().map(DialogueTarget::playerId).toList());
        assertEquals(List.of("Hello, traveller."), port.sent);
        assertEquals(List.of("Hello, traveller."), port.privateReplies);
        assertEquals(1, requests.size());
    }

    @Test
    void aClickWhileTheInvitationIsBeingWrittenDeliversItsOriginalWordsPrivatelyOnce() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertTrue(port.privateReplies.isEmpty());
        complete(0, "Good morning, traveller.");
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(List.of("Good morning, traveller."), port.privateReplies);
        assertEquals(List.of("Good morning, traveller."), port.sent);
        assertEquals(1, requests.size());
    }

    @Test
    void aFreshClickAfterAnIgnoredInvitationDoesNotReplayItsWords() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Will you stay a while?");
        for (int elapsed = 0; elapsed < PlayerDialogueService.FIRST_WORD_TICKS; elapsed += PlayerDialogueService.SWEEP_PERIOD_TICKS) {
            service.sweep();
        }
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertEquals(List.of("Will you stay a while?"), port.privateReplies);
        assertEquals(List.of("Will you stay a while?"), port.sent);
        assertEquals(1, requests.size());
    }

    @Test
    void switchingResidentsNotifiesTheNewChatOnceAndOnlyWhenItOpens() {
        var next = addResident(player);
        service.open(player,entity);
        service.say(player,entity,"How is the walk?");
        drain();
        assertEquals(PlayerDialogueService.SWITCHING, service.open(player,next));
        assertEquals(List.of(entity),port.starts.stream().map(DialogueTarget::entityId).toList());
        complete(0,"The walk is lovely.");
        assertEquals(List.of(entity,next),port.starts.stream().map(DialogueTarget::entityId).toList());
        assertEquals(Optional.of(next),service.partner(player));
    }

    @Test
    void aPrivateLineCannotOpenANewConversationOnAReboundBody() {
        service.open(player, entity);
        DialogueSession clicked = service.chatFocus(player).orElseThrow();
        UUID replacement = UUID.randomUUID();
        port.targets.put(entity, target(actor, replacement, entity, player));
        residents.put(actor, resident(actor, replacement, "Bob"));

        var result = service.sayFromChat(clicked, "Only for the resident I clicked.").orElseThrow().join();

        assertEquals("dialogue_resident_changed", result.reason());
        assertTrue(service.chatFocus(player).isEmpty());
        assertTrue(requests.isEmpty());
        verifyNoInteractions(writer);
    }

    @Test
    void onlyAResidentsClearPublishedGoodbyeMayEndTheClickedConversation() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        service.say(player, entity, "The west field has grass.");
        drain();
        complete(0, "Thanks.");
        assertTrue(service.chatFocus(player).isPresent());
        service.say(player, entity, "Which field?");
        drain();
        complete(1, "Goodbye.");
        assertTrue(service.chatFocus(player).isPresent(), "the player's question still needs answering");
        service.say(player, entity, "There are no lambs in the west field.");
        drain();
        complete(2, "That settles it. Take care.");
        assertEquals("That settles it. Take care.", port.sent.getLast());
        assertTrue(service.chatFocus(player).isEmpty());
        verify(writer).remember(any(), any(), any());
    }

    @Test
    void aVisitorWhoHasFinishedAnAccountGetsTheResidentsAcknowledgmentAndCanLeave() {
        askAboutTheHorses();
        var last = service.sayFromChat(service.chatFocus(player).orElseThrow(),
                "I didn't notice their markings. Wouldn't know what to look for. I don't think they went far.").orElseThrow();
        drain();
        complete(2, "No matter, friend. Where did you last see them, and what was the ground like?");

        assertEquals("No matter, friend. Take care.", port.sent.getLast());
        assertEquals(port.sent.getLast(), last.join().receipt().orElseThrow().residentText());
        assertTrue(service.chatFocus(player).isEmpty());
        assertEquals(3, requests.size());
    }

    @Test
    void aRepeatedSheepQuestionBeforeXaviersOwnFarewellDoesNotTrapTheVisitorsNextChat() {
        finishXaviersSheepAccount();
        complete(2, "No matter, friend. Where did you see them last, and what did you make of the land around them? Goodbye for now.");
        assertEquals("No matter, friend. Goodbye for now.", port.sent.getLast());
        assertTrue(service.chatFocus(player).isEmpty());
        assertEquals(3, requests.size());
    }

    @Test
    void aResidentCanFollowTheFinishedSheepAccountWithAGenuinelyDifferentQuestion() {
        finishXaviersSheepAccount();
        complete(2, "No matter, friend. Where did you see them last?! How was the village fair?");
        assertEquals("No matter, friend. How was the village fair?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(3, requests.size());
    }

    private void finishXaviersSheepAccount() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        service.say(player, entity, "Open grass and no lambs yet"); drain();
        complete(0, "Did the sheep look well fed, and which way were they heading when you saw them?");
        service.say(player, entity, "They looked good and started to head more west."); drain();
        complete(1, "Did you notice their wool, and how far west did they wander before you lost sight of them?");
        service.say(player, entity, "I did not notice their wool. Would not know what to look for. I don't think they made it far.");
        drain();
    }

    @Test
    void aDirectAnswerRemovesXaviersRepeatedQuestionAndKeepsHisNextSubject() {
        String direction = "Which way were the sheep heading?";
        service.open(player, entity);
        service.say(player, entity, "I passed a flock on my way in."); drain();
        complete(0, direction);
        service.say(player, entity, "They were heading west."); drain();
        complete(1, "Thanks for the news. " + direction + " Did the lambs look healthy?");
        assertEquals("Thanks for the news. Did the lambs look healthy?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
        service.say(player, entity, "Yes."); drain();
        complete(2, "Good to hear. Did the lambs look healthy?");
        assertEquals("Good to hear.", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(3, requests.size());
    }

    @Test
    void xavierCanFollowUpOnTheLambsWithoutCirclingBackToTheAnsweredFlockDirection() {
        String direction = "Which way were the sheep heading?";
        service.open(player, entity);
        service.say(player, entity, "I passed a flock on my way in."); drain();
        complete(0, direction);
        service.say(player, entity, "They were heading west."); drain();
        complete(1, "Thanks for the news. Did the lambs look healthy?");
        service.say(player, entity, "Yes."); drain();
        complete(2, "Good to hear. " + direction + " Were the lambs keeping up?");
        assertEquals("Good to hear. Were the lambs keeping up?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(3, requests.size());
    }

    @Test
    void anAnswerAboutTheWholeGroupSettlesTheQuestionWhileAnExceptionAllowsAFollowUp() {
        String question = "Were the lambs keeping up?";
        service.open(player, entity);
        service.say(player, entity, "I passed a flock."); drain();
        complete(0, question);
        service.say(player, entity, "Yes, all but one."); drain();
        complete(1, question);
        assertEquals(question, port.sent.getLast());
        service.say(player, entity, "Yes, all of them."); drain();
        complete(2, "Glad to hear it. " + question);
        assertEquals("Glad to hear it.", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
    }

    @Test
    void rephrasingWhichWayKeepsTheAnsweredDirectionAndTheResidentsOtherQuestionsDistinct() {
        service.open(player, entity);
        service.say(player, entity, "I saw some sheep on the way here."); drain();
        complete(0, "Which way were the sheep heading?");
        service.say(player, entity, "They were heading west."); drain();
        complete(1, "Thanks. What direction were the sheep heading? Were the lambs keeping up?");
        assertEquals("Thanks. Were the lambs keeping up?", port.sent.getLast());
        service.say(player, entity, "Yes."); drain();
        complete(2, "Good to hear. Which direction were the sheep heading? Which direction are the sheep heading?");
        assertEquals("Good to hear. Which direction are the sheep heading?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(3, requests.size());
    }

    @Test
    void aNamedPastFactStaysAnsweredThroughAnAnsweredFollowUp() {
        service.open(player, entity);
        service.say(player, entity, "I passed the mill."); drain();
        complete(0, "Did the mill flood?");
        service.say(player, entity, "Yes."); drain();
        complete(1, "Was the bridge intact?");
        service.say(player, entity, "Yes."); drain();
        complete(2, "Glad you got across. Did the mill flood? Is the mill flooded now?");
        assertEquals("Glad you got across. Is the mill flooded now?", port.sent.getLast());
        assertEquals(3, requests.size());
    }

    @Test
    void aDirectionQuestionCanReopenWhenTheVisitorIntroducesAnotherFlock() {
        String direction = "Which way were the sheep heading?";
        service.open(player, entity);
        service.say(player, entity, "I passed a flock on my way in."); drain();
        complete(0, direction);
        service.say(player, entity, "They were heading west."); drain();
        complete(1, "Did the lambs look healthy?");
        service.say(player, entity, "Yes, but then I saw another flock."); drain();
        complete(2, direction);
        assertEquals(direction, port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
    }

    @Test
    void uncertaintyOtherTravellersAndNewDetailsKeepTheDirectionalQuestionOpen() {
        String question = "Which way were the sheep heading?";
        service.open(player, entity);
        service.say(player, entity, "I saw the flock."); drain();
        complete(0, question);
        int turn = 0;
        for (String answer : List.of("I don't know.", "Maybe west.", "I was heading west.",
                "West, but the lambs went east.", "Could you repeat that?")) {
            service.say(player, entity, answer); drain(); complete(++turn, question);
            assertEquals(question, port.sent.getLast());
            assertTrue(service.chatFocus(player).isPresent());
        }
        service.say(player, entity, "West, toward the hills."); drain();
        complete(++turn, "Thanks. Were the lambs heading west as well?");
        assertEquals("Thanks. Were the lambs heading west as well?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());

        String destination = "Which way were you heading?";
        service.say(player, entity, "What about the rest of the village?"); drain();
        complete(++turn, destination);
        service.say(player, entity, "You were going east."); drain(); complete(++turn, destination);
        assertEquals(destination, port.sent.getLast(), "The resident's direction does not answer for the player");
        service.say(player, entity, "I was going east."); drain(); complete(++turn, "Thanks. " + destination);
        assertEquals("Thanks.", port.sent.getLast()); assertTrue(service.chatFocus(player).isPresent());
    }

    @Test
    void admittingUncertaintyCanIntroduceAnotherQuestionOrAnEntirelyNewSubject() {
        askAboutTheHorses();
        service.say(player, entity, "I didn't notice their markings. Where is the mill?");
        drain();
        complete(2, "By the river. Would you like directions?");
        assertEquals("By the river. Would you like directions?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());

        service.say(player, entity, "That's all I know about that. My brother is visiting the mill today.");
        drain();
        complete(3, "Is he coming for flour?");
        assertEquals("Is he coming for flour?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
    }

    @Test
    void theResidentCanChangeSubjectWhenTheVisitorHasNothingMoreToAdd() {
        askAboutTheHorses();
        service.say(player, entity, "That's all I know.");
        drain();
        complete(2, "Thanks. How was the village fair?");
        assertEquals("Thanks. How was the village fair?", port.sent.getLast());
        assertTrue(service.chatFocus(player).isPresent());
    }

    @Test
    void aPartialObservationCanStillBeFollowedUpAndAnOpenDecisionIsNeverClosed() {
        ConversationActions actions = org.mockito.Mockito.spy(ConversationActions.none());
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6), writer, unheld(), actions, TurnKnowledge.plain(), line -> { });
        askAboutTheHorses();
        service.say(player, entity, "I didn't notice their markings.");
        drain();
        complete(2, "Could you tell which way they went?");
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals("Could you tell which way they went?", port.sent.getLast());

        org.mockito.Mockito.doReturn(true).when(actions).hasUnfinishedAction(any());
        service.say(player, entity, "That's all I know.");
        drain();
        complete(3, "Would you like to finish what we arranged?");
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals("Would you like to finish what we arranged?", port.sent.getLast());
    }

    @Test
    void aRefusedClosingAcknowledgmentCannotRetireTheConversation() {
        askAboutTheHorses();
        var pending = service.say(player, entity, "I didn't see anything else.");
        drain();
        port.available = false;
        complete(2, "Thanks. Where did they go?");
        assertEquals("dialogue_publication_rejected", pending.join().reason());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(2, port.sent.size());
    }

    private void askAboutTheHorses() {
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        service.say(player, entity, "I saw horses on grass west of town.");
        drain();
        complete(0, "Which way were they heading?");
        service.say(player, entity, "West, toward the hills.");
        drain();
        complete(1, "Did you see their markings, and how far did they go?");
    }

    @Test
    void aSilentClickOnAGreetingExpiresLikeAnEmptyOpeningWithoutPayingForARecollection() {
        ResidentHoldPort holds = enableProactiveHold();
        var detached = mock(ai.epic.minds.runtime.DetachedMind.class);
        when(minds.detached()).thenReturn(detached);
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "How are you today?");
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertTrue(service.chatFocus(player).isPresent());
        for (int elapsed = 20; elapsed < 1_200; elapsed += PlayerDialogueService.SWEEP_PERIOD_TICKS) {
            service.sweep();
        }
        assertTrue(service.chatFocus(player).isPresent(), "A silent visitor has sixty seconds to answer");
        verify(holds, never()).release(any());
        service.sweep();
        assertTrue(service.chatFocus(player).isEmpty(), "Only the resident spoke; this is still a silent opening");
        assertEquals(1, requests.size(), "Only the greeting was generated");
        verify(holds).release(any());
        verifyNoInteractions(writer, detached);
    }

    @Test
    void theOpeningMinuteStartsAtTheActualClickEvenBetweenSweepsOrAtTickRollover() {
        var holds = enableProactiveHold();
        int clicked = Integer.MAX_VALUE - 10;
        port.tick = java.util.OptionalInt.of(clicked);
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "How are you today?");
        service.open(player, entity);
        for (int elapsed = 19; elapsed < 1_200; elapsed += 20) {
            port.tick = java.util.OptionalInt.of(clicked + elapsed);
            service.sweep();
        }
        assertTrue(service.chatFocus(player).isPresent(), "1,199 actual ticks have elapsed");
        verify(holds, never()).release(any());
        port.tick = java.util.OptionalInt.of(clicked + 1_200);
        service.sweep();
        assertTrue(service.chatFocus(player).isEmpty());
        verify(holds).release(any());
        verifyNoInteractions(writer);
        assertEquals(1, requests.size());
    }

    @Test
    void anUnansweredClickDoesNotWaitPastItsMinuteForAnUnsolicitedReplyStillBeingGenerated() {
        var holds = enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        service.open(player, entity);
        for (int elapsed = 20; elapsed <= 1_200; elapsed += PlayerDialogueService.SWEEP_PERIOD_TICKS) {
            service.sweep();
        }
        assertTrue(service.chatFocus(player).isEmpty());
        verify(holds).release(any());
        complete(0, "I have something to ask.");
        assertTrue(port.sent.isEmpty());
        verifyNoInteractions(writer);
        assertEquals(1, requests.size());
    }

    @Test
    void leavingAfterClickingAnInvitationCannotSendTheResidentAloneToTheMemoryWriter() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning.");
        service.open(player, entity);
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void bedtimeWhileASilentVisitorIsListeningCannotBuyAnotherResidentLine() {
        ResidentHoldPort owner = enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good evening.");
        service.open(player, entity);
        when(owner.leaving(any())).thenReturn(Optional.of(
                new ResidentHoldPort.Leaving(ResidentHoldPort.DAY_OVER, Optional.empty(), 200, 200)));
        service.sweep();
        drain();
        assertEquals(1, requests.size());
        service.end(player);
        verifyNoInteractions(writer);
    }

    @Test
    void aPlayerWhoAnswersAnInvitationCanRememberBothSidesOfTheExchange() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning.");
        service.open(player, entity);
        service.sayFromChat(service.chatFocus(player).orElseThrow(), "Morning. My garden is full of roses.");
        drain();
        complete(1, "I like roses too.");
        service.end(player);
        verify(writer).remember(any(), argThat(turns -> turns.size() == 2
                && !turns.getFirst().playerSpoke() && turns.getLast().playerSpoke()), any());
    }

    @Test
    void repeatedUnansweredInvitationsDoNotCaptureChatOrCreatePlayerMemory() {
        ResidentHoldPort owner = enableProactiveHold();
        var detached = mock(ai.epic.minds.runtime.DetachedMind.class);
        when(minds.detached()).thenReturn(detached);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, FirstWords.CAME_UP));
            drain();
            for (int i = 0; i < ConversationHolds.RENEW_TICKS / PlayerDialogueService.SWEEP_PERIOD_TICKS + 1; i++) { service.sweep(); }
            complete(attempt, "Want to talk?");
            assertTrue(service.chatFocus(player).isEmpty());
            for (int i = 0; i < PlayerDialogueService.FIRST_WORD_TICKS / PlayerDialogueService.SWEEP_PERIOD_TICKS; i++) { service.sweep(); }
            assertFalse(service.inConversation(player));
        }
        verify(owner, org.mockito.Mockito.atLeast(4)).hold(any(), any(), anyInt());
        verify(owner, times(2)).release(any());
        verify(writer, never()).remember(any(), any(), any());
        verifyNoInteractions(detached);
        assertEquals(2, requests.size());
    }

    @Test
    void aFirstWordWaitsForActiveStandingAndDisappearsIfTheHoldIsLostWhileGenerating() {
        ResidentHoldPort owner = enableProactiveHold();
        when(owner.observedStanding(any())).thenReturn(Optional.of(ResidentHoldPort.Standing.pending("stopping")));
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, FirstWords.CAME_UP));
        drain();
        assertTrue(requests.isEmpty());
        when(owner.observedStanding(any())).thenReturn(Optional.of(ResidentHoldPort.Standing.EFFECTIVE));
        service.sweep(); drain();
        assertEquals(1, requests.size());
        when(owner.observedStanding(any())).thenReturn(Optional.empty());
        complete(0, "Want to talk?");
        assertTrue(port.sent.isEmpty());
        assertFalse(service.inConversation(player));
        verify(writer, never()).remember(any(), any(), any());
    }

    @Test
    void aFirstWordTakesNoChatAndUnansweredIsDroppedWithNothingRemembered() {
        enableProactiveHold();
        assertEquals(PlayerDialogueService.SPOKE_FIRST, service.speakFirst(player, entity, FirstWords.CAME_UP));
        drain();
        assertEquals(1, requests.size(), "one request, for the first word");
        assertEquals("[A visitor is nearby and looking your way.]", requests.getFirst().input());
        complete(0, "Good morning, traveller.");
        assertEquals(List.of("Good morning, traveller."), port.sent);
        assertTrue(service.inConversation(player));
        assertEquals(Optional.empty(), service.partner(player),
                "a chat line not aimed at the resident stays public chat and reaches no model");
        assertEquals("dialogue_player_talking", service.speakFirst(player, entity, FirstWords.CAME_UP),
                "no second first word while one waits");

        for (int elapsed = 20; elapsed < 400; elapsed += PlayerDialogueService.SWEEP_PERIOD_TICKS) {
            service.sweep();
        }
        assertTrue(service.inConversation(player), "an invitation is still waiting after 380 ticks");
        service.sweep();
        assertFalse(service.inConversation(player), "an unaccepted invitation ends after 400 ticks");
        assertFalse(service.talking(actor));
        verify(writer, never()).remember(any(), any(), any());
        assertEquals(1, requests.size(), "and it cost that one request and nothing more");
    }

    @Test
    void clickingAnInvitationWithAStaleBodyCannotClaimChat() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning.");
        port.available = false;

        assertEquals("dialogue_target_unavailable", service.open(player, entity));
        assertTrue(service.chatFocus(player).isEmpty());
        verifyNoInteractions(writer);
    }

    @Test
    void aPublishedInvitationWhoseHoldEndedBeforeTheClickCannotClaimChat() {
        ResidentHoldPort owner = enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning.");
        when(owner.observedStanding(any())).thenReturn(Optional.empty());

        assertEquals("dialogue_resident_busy", service.open(player, entity));
        assertTrue(service.chatFocus(player).isEmpty());
        assertFalse(service.inConversation(player));
        assertEquals(1, requests.size());
        verifyNoInteractions(writer);
    }

    @Test
    void anAlarmThatCallsTheResidentAwayAfterItsInvitationPrecedesTheClick() {
        ResidentHoldPort owner = enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning.");
        when(owner.leaving(any())).thenReturn(Optional.of(new ResidentHoldPort.Leaving(
                ResidentHoldPort.VILLAGE_ALARMED, Optional.empty(), 800, 0)));

        assertEquals("dialogue_resident_busy", service.open(player, entity));
        assertTrue(service.chatFocus(player).isEmpty());
        assertEquals(1, requests.size());
        verifyNoInteractions(writer);
    }

    @Test
    void anAnsweredFirstWordIsTheConversationsFirstTurnAndRememberedWithIt() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        complete(0, "Good morning, traveller.");

        assertEquals("dialogue_not_open", service.say(player, entity, "Public chatter").join().reason());
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        assertTrue(service.chatFocus(player).isPresent());
        CompletableFuture<DialogueTurnResult> answer = service.say(player, entity, "Good morning to you too.");
        drain();
        complete(1, "Fine weather for it.");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, answer.join().status());
        assertEquals(Optional.of(entity), service.partner(player), "now the player's own conversation");
        for (int sweep = 0; sweep < PlayerDialogueService.FIRST_WORD_TICKS / PlayerDialogueService.SWEEP_PERIOD_TICKS;
                sweep++) {
            service.sweep();
        }
        assertTrue(service.inConversation(player), "an answered first word is not dropped");
        service.end(player);
        verify(writer).remember(any(), argThat(turns -> turns.size() == 2
                && turns.getFirst().playerText().equals(FirstWords.CAME_UP)
                && turns.getFirst().residentText().equals("Good morning, traveller.")), any());
    }

    @Test
    void aPlayerWhoSpeaksBeforeTheFirstWordIsOutIsAnsweredAndTheFirstWordIsDropped() {
        enableProactiveHold();
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();
        // On the test server a scripted player's opening line came while a first word was still being written,
        // and was refused as dialogue_turn_pending.
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
        CompletableFuture<DialogueTurnResult> line = service.say(player, entity, "What do you ask for your bread?");
        drain();
        assertEquals(2, requests.size(), "the player's line is asked for at once");
        complete(0, "Good morning, traveller.");
        complete(1, "Three loaves for an emerald.");
        assertEquals(DialogueTurnResult.Status.PUBLISHED, line.join().status());
        assertEquals(List.of("Three loaves for an emerald."), port.sent, "the overtaken first word is not shown");
        assertEquals(Optional.of(entity), service.partner(player));
    }

    @Test
    void aRightClickOnAnotherResidentLeavesAGreetingStillBeingWrittenAndOpensTheTalkWithThatOne() {
        enableProactiveHold();
        UUID otherEntity = addResident(player);
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();

        // On the test server at 14:33 a scripted player greeted this way was refused the resident it clicked.
        assertEquals(PlayerDialogueService.OPENED, service.open(player, otherEntity));
        complete(0, "Good morning, traveller.");

        assertEquals(Optional.of(otherEntity), service.partner(player), "the talk is with the one clicked");
        assertFalse(service.talking(actor), "the greeter is let go");
        assertTrue(port.sent.isEmpty(), "the greeting still being written is never shown");
        assertEquals(1, requests.size(), "it ran on unused, and nothing more was asked of it");
        verify(writer, never()).remember(any(), any(), any());
    }

    @Test
    void clickingAnotherResidentRedirectsTheNextPrivateLineAndDropsTheUnansweredGreeting() {
        enableProactiveHold();
        UUID otherEntity = addResident(player);
        service.speakFirst(player, entity, FirstWords.CAME_UP);
        drain();

        // While the greeting was still being written such a line was refused as dialogue_turn_pending.
        assertEquals(PlayerDialogueService.OPENED, service.open(player, otherEntity));
        CompletableFuture<DialogueTurnResult> line = service.say(player, otherEntity, "And you, what do you ask for bread?");
        drain();
        complete(0, "Good morning, traveller.");
        complete(1, "Three loaves for an emerald.");
        assertEquals(List.of("Three loaves for an emerald."), port.sent, "the greeting is never shown");

        assertEquals(DialogueTurnResult.Status.PUBLISHED, line.join().status());
        assertEquals(Optional.of(otherEntity), service.partner(player));
        assertFalse(service.talking(actor));
        service.end(player);
        verify(writer).remember(argThat(target -> target.entityId().equals(otherEntity)),
                argThat(turns -> turns.size() == 1), any());
        verify(writer, never()).remember(argThat(target -> target.entityId().equals(entity)), any(), any());
    }
}
