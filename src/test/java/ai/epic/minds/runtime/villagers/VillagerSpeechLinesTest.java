package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerSpeechService;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that a line is asked of Villagers' speech service as Minds' holder, within
 * Villagers' bounds, and that nothing Villagers would refuse outright, and nothing off the server
 * thread or after the provider is lost, reaches the mocked service. Tests this consumer's use of
 * the public contract, not the Villagers implementation.
 */
final class VillagerSpeechLinesTest {
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerSpeechService service = mock(VillagerSpeechService.class);
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicBoolean available = new AtomicBoolean(true);
    private final UUID actor = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final VillagerSpeechLines speech = new VillagerSpeechLines(api, main::get, available::get);

    @BeforeEach
    void provider() {
        when(api.speech()).thenReturn(service);
        when(service.say(any(), any(), anyString(), anyInt(), any())).thenReturn(ApiResult.success(12_345L));
    }

    @Test
    void aLineIsAskedAsMindsHolderForItsAudienceWithinVillagersBounds() {
        assertTrue(speech.say(actor, "  Morning, Tom.  ", 70, List.of(player)));
        verify(service).say(VillagerSpeechService.HOLDER, new ActorId(actor), "Morning, Tom.", 70, Set.of(player));

        speech.say(actor, "Short.", 5, List.of(player));
        verify(service).say(VillagerSpeechService.HOLDER, new ActorId(actor), "Short.", VillagerSpeechService.MIN_TICKS,
                Set.of(player));
        speech.say(actor, "Long.", 5_000, List.of(player));
        verify(service).say(VillagerSpeechService.HOLDER, new ActorId(actor), "Long.", VillagerSpeechService.MAX_TICKS,
                Set.of(player));
        assertEquals(VillagerSpeechService.MAX_TEXT_LENGTH, speech.maxCharacters());
    }

    @Test
    void whatVillagersWouldRefuseIsNotSentAndARefusalIsReportedAsNotShown() {
        assertFalse(speech.say(actor, "   ", 70, List.of(player)));
        assertFalse(speech.say(actor, "x".repeat(VillagerSpeechService.MAX_TEXT_LENGTH + 1), 70, List.of(player)));
        assertFalse(speech.say(actor, "Morning.", 70, List.of()));
        verifyNoInteractions(service);

        when(service.say(any(), any(), anyString(), anyInt(), any())).thenReturn(
                ApiResult.failure(ApiOutcome.CONFLICT, "resident_not_in_talk", "Not in talk."));
        assertFalse(speech.say(actor, "Morning.", 70, List.of(player)));
        when(service.say(any(), any(), anyString(), anyInt(), any())).thenThrow(new IllegalStateException("private"));
        assertFalse(speech.say(actor, "Morning.", 70, List.of(player)));
    }

    @Test
    void nothingReachesVillagersOffTheServerThreadOrOnceItIsLost() {
        main.set(false);
        assertFalse(speech.say(actor, "Morning.", 70, List.of(player)));
        main.set(true);
        available.set(false);
        assertFalse(speech.say(actor, "Morning.", 70, List.of(player)));

        verifyNoInteractions(service);
    }
}
