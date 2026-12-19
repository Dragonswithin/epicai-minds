package ai.epic.minds.runtime.dialogue;

import static org.mockito.Mockito.*;
import ai.epic.minds.memory.PlayerMeeting;
import ai.epic.minds.runtime.DetachedMind;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class PublishedPlayerMeetingsTest {
    private final DetachedMind memory = mock(DetachedMind.class);
    private final UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID();
    private final Instant at = Instant.EPOCH;

    private PublishedDialogue publication(boolean playerSpoke) {
        return new PublishedDialogue(UUID.randomUUID(), actor, character, player, "AccountNeverStored",
                "No name given.", "Good morning.", at, playerSpoke);
    }

    @Test
    void admittedPlayerLineWithoutSuccessfulReplyCannotRemainAnAbsenceCertificate() {
        var result = new java.util.concurrent.CompletableFuture<DialogueTurnResult>();
        UUID publication = UUID.randomUUID();
        PublishedPlayerMeetings.begin(memory, character, publication, result);
        verify(memory).beginMeeting(character, publication);
        verify(memory, never()).rememberMeeting(any());
        result.completeExceptionally(new IllegalStateException("publication failed"));
        verify(memory).incompleteMeetings(character);
    }

    @Test
    void actualPermittedPublicationStoresOnlyExactUuidAndTime() {
        var publication = publication(true);
        PublishedPlayerMeetings.record(memory, publication, () -> true);
        verify(memory).rememberMeeting(new PlayerMeeting(publication.turnId(), actor, character, player, at));
        verifyNoMoreInteractions(memory);
    }

    @Test
    void anUnaskedGreetingLeavesMeetingEvidenceUntouchedAndLostPermissionInvalidatesAnAdmittedTurn() {
        PublishedPlayerMeetings.record(memory, publication(false), () -> true);
        verifyNoInteractions(memory);
        PublishedPlayerMeetings.record(memory, publication(true), () -> false);
        verify(memory).incompleteMeetings(character);
        verifyNoMoreInteractions(memory);
    }

    @Test
    void rejectedStorageAdmissionDoesNotUndoPublishedSpeechOrCertifyAbsence() {
        doThrow(new IllegalStateException("closed")).when(memory).rememberMeeting(any());
        PublishedPlayerMeetings.record(memory, publication(true), () -> true);
        verify(memory).rememberMeeting(any());
        verify(memory).incompleteMeetings(character);
    }
}
