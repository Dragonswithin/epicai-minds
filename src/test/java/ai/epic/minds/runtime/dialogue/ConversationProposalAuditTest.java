package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.minds.llm.ProposedAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Checks proposal-boundary evidence, privacy and logger/callback failures without a provider or server. */
final class ConversationProposalAuditTest {
    private final UUID player = UUID.randomUUID();
    private final DialogueTarget target =
            new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), player, "Sam", "Bob");
    private final ResidentActionPort port = mock(ResidentActionPort.class);
    private final List<String> notices = new ArrayList<>();
    private final List<String> logged = new ArrayList<>();

    @BeforeEach
    void aTakeCanBeOfferedButNotSubmittedWithoutConsent() {
        when(port.offer(any(), any())).thenReturn(Optional.of(new ResidentActionPort.Offer(
                Set.of(ResidentActionPort.Kind.TAKE), Map.of(), List.of(), Optional.empty())));
    }

    @Test
    void noProposalIsAuditedWithoutCreatingAnOfferOrRequest() {
        ConversationActions actions = new ConversationActions(() -> Optional.of(port),
                actor -> ActionSenses.NOTHING, (id, text) -> notices.add(text), logged::add);
        actions.afterReply(target, Optional.empty(), List.of());
        assertEquals(List.of("Resident proposal: kind=none outcome=none player=" + player
                + " actor=" + target.actorId()), logged);
        verify(port, never()).submit(any());
        assertTrue(notices.isEmpty());
        verify(port, never()).prepareApproval(any());
    }

    @Test
    void failedDispatchIsDistinctFromNoneAndNeverLogsPrivateFieldsOrFailureText() {
        ConversationActions failing = new ConversationActions(() -> Optional.of(port),
                actor -> ActionSenses.NOTHING, (id, text) -> {
                    throw new IllegalStateException("private callback details and words");
                }, logged::add);
        ProposedAction take = new ProposedAction("take", "private place", "", List.of(),
                List.of(new ProposedAction.Item("emerald", 1)));
        failing.afterReply(target, Optional.of(take), List.of());
        List<String> proposals = logged.stream().filter(line -> line.startsWith("Resident proposal:")).toList();
        assertEquals(List.of("Resident proposal: kind=take outcome=proposed player=" + player
                        + " actor=" + target.actorId(),
                "Resident proposal: kind=take outcome=failed player=" + player
                        + " actor=" + target.actorId()), proposals);
        assertTrue(logged.stream().noneMatch(line -> line.contains("private")));
        verify(port, never()).submit(any());
    }

    @Test
    void aBrokenProposalLoggerCannotChangeTheConsentBoundary() {
        ConversationActions brokenLogger = new ConversationActions(() -> Optional.of(port),
                actor -> ActionSenses.NOTHING, (id, text) -> notices.add(text), line -> {
                    throw new IllegalStateException("logger unavailable");
                });
        brokenLogger.afterReply(target, Optional.of(new ProposedAction("take", "", "", List.of(),
                List.of(new ProposedAction.Item("emerald", 1)))), List.of());
        assertTrue(notices.stream().noneMatch(line -> line.contains("Right-click")));
        verify(port, never()).submit(any());
    }
}
