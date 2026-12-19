package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ProposedAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Runs the current player's published gift intent and model proposal through the actual action owners. */
final class PlayerGiftRequestTest extends PlayerDialogueTestFixture {
    private final ResidentActionPort owner = mock(ResidentActionPort.class);
    private final List<String> proposalLog = new ArrayList<>();
    private static final ProposedAction OPEN = new ProposedAction("open_gift", "", "", List.of(), List.of());

    @BeforeEach void attachWindowOwner() {
        when(owner.offer(actor, player)).thenReturn(Optional.of(new ResidentActionPort.Offer(Set.of(), Map.of(), List.of(), Optional.empty())));
        when(owner.giftAvailable(actor, character, player)).thenReturn(true);
        when(owner.openGift(actor, character, player)).thenReturn(CompletableFuture.completedFuture(Optional.of(UUID.randomUUID())));
        var actions = new ConversationActions(() -> Optional.of(owner), id -> ActionSenses.NOTHING, (id, notice) -> {}, proposalLog::add);
        service = new PlayerDialogueService(minds, port, callbacks::add, mainThread::get, clock,
                new PlayerDialogueSettings(true, 8, 4, 6), writer, unheld(), actions, TurnKnowledge.plain(), line -> {});
        assertEquals(PlayerDialogueService.OPENED, service.open(player, entity));
    }

    private void propose(int turn, ProposedAction action) {
        generations.get(turn).complete(LanguageModelResult.completed(requests.get(turn), "Of course.", Optional.of(action)));
        drain();
    }

    @Test void aPublishedModelRequestCanOpenTheSameSpeakersRealMenuOnceWithoutMovingAnyItems() {
        service.sayFromChat(service.chatFocus(player).orElseThrow(), "Hi Bob I have a gift for you.");
        drain();
        var options = com.google.gson.JsonParser.parseString(requests.getFirst().context()).getAsJsonObject();
        assertTrue(options.getAsJsonObject("you_can_do").has("open_gift"));
        verify(owner, never()).openGift(any(), any(), any());
        propose(0, OPEN);
        assertEquals(List.of("Of course."), port.sent);
        verify(owner).openGift(actor, character, player);
        verify(owner, never()).submit(any());
        assertTrue(service.chatFocus(player).isPresent());
        assertEquals(1, requests.size());
    }

    @Test void anOpenIsReportedOnlyAfterTheOwnerConfirmsTheOriginalSession() {
        var result = new CompletableFuture<Optional<UUID>>();
        when(owner.openGift(actor, character, player)).thenReturn(result);
        service.say(player, entity, "I want to give you a gift.");
        drain();
        propose(0, OPEN);
        assertTrue(proposalLog.stream().noneMatch(line -> line.contains("kind=open_gift")));

        result.complete(Optional.of(UUID.randomUUID()));
        assertEquals(1, proposalLog.stream().filter(line -> line.contains("kind=open_gift outcome=opened")).count());
        verify(owner).openGift(actor, character, player);
    }

    @Test void aLostOpenReplyCannotClaimOpeningOrRetryThePlayersRequest() {
        var result = new CompletableFuture<Optional<UUID>>();
        when(owner.openGift(actor, character, player)).thenReturn(result);
        service.say(player, entity, "I want to give you a gift.");
        drain();
        propose(0, OPEN);
        result.completeExceptionally(new java.util.concurrent.TimeoutException("owner reply timed out"));
        assertTrue(proposalLog.stream().anyMatch(line -> line.contains("kind=open_gift outcome=unconfirmed")));
        assertTrue(proposalLog.stream().noneMatch(line -> line.contains("outcome=opened")));
        verify(owner).openGift(actor, character, player);
        verify(owner, never()).submit(any());
    }

    @Test void aRealGiftWindowCanOpenEvenWhenThereIsNoCommissionedWorkMenu() {
        when(owner.offer(actor, player)).thenReturn(Optional.empty());
        service.say(player, entity, "I have a present for you.");
        drain();
        assertTrue(requests.getFirst().actions());
        assertTrue(requests.getFirst().context().contains("open_gift"));
        propose(0, OPEN);
        verify(owner).openGift(actor, character, player);
    }

    @Test void anUninvitedRequestAnItemizedRequestAndAnUnavailableOwnerCannotOpenAWindow() {
        service.say(player, entity, "What do you weave?");
        drain();
        assertFalse(requests.getFirst().context().contains("open_gift"));
        propose(0, OPEN);
        service.say(player, entity, "I want to give you something.");
        drain();
        var priced = new ProposedAction("open_gift", "", "", List.of(), List.of(new ProposedAction.Item("bread", 3)));
        propose(1, priced);
        when(owner.giftAvailable(actor, character, player)).thenReturn(false);
        service.say(player, entity, "I want to give you a present.");
        drain();
        assertFalse(requests.get(2).context().contains("open_gift"));
        propose(2, OPEN);
        verify(owner, never()).openGift(any(), any(), any());
        verify(owner, never()).submit(any());
    }

    @Test void aNewTurnAdmittedWhileTheFirstReceiptIsBeingDeliveredCannotInheritItsWindow() {
        var first = service.say(player, entity, "I want to give you a gift.");
        drain();
        first.thenRun(() -> service.say(player, entity, "Actually, how is your work?"));
        propose(0, OPEN);
        assertEquals(2, requests.size());
        verify(owner, never()).openGift(any(), any(), any());
        propose(1, OPEN);
        verify(owner, never()).openGift(any(), any(), any());
    }

    @Test void theSpeakerEndingOrChangingTheSessionBeforePublicationCannotOpenIt() {
        service.say(player, entity, "I brought you a gift.");
        drain();
        service.end(player);
        service.open(player, entity);
        propose(0, OPEN);
        verify(owner, never()).openGift(any(), any(), any());
    }
}
