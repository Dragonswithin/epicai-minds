package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.DisabledLanguageModel;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelState;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.memory.MemoryStorageState;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks what {@link ActorMindService#state} and its spend reads say for an operator or an AI tool:
 * the owners' own records gathered from any thread, with nothing sent, changed or read of the world.
 * Provider and storage are mocks.
 */
final class ActorMindServiceStateTest {
    private final ActorContextReader contexts = mock(ActorContextReader.class);
    private final DurableActorMemory memory = mock(DurableActorMemory.class);
    private final MemoryStorageState storage = new MemoryStorageState(2, 128, false, Optional.empty(), Optional.empty());

    @Test
    void theStateIsWhatTheProviderAndTheStorageWorkerReportOfThemselves() {
        LanguageModel model = mock(LanguageModel.class);
        LanguageModelState provider = new LanguageModelState(1, 2, 3, 4, false,
                Optional.of(new LanguageModelState.Failure("model_busy", Duration.ofSeconds(9))), Optional.empty());
        when(model.states()).thenReturn(List.of(provider));
        when(memory.state()).thenReturn(storage);
        ActorMindService service = service(model);

        assertEquals(new ActorMindService.State(0, 5, false, List.of(provider), storage), service.state(),
                "read off the server thread, which this service refuses for everything that touches the world");
        verify(model).states();
        verify(memory).state();
        verifyNoMoreInteractions(model, memory);
        verifyNoInteractions(contexts);
    }

    @Test
    void withoutAProviderThereIsNoModelStateAndAnUnmeteredBudgetExplainsNoRefusal() {
        when(memory.state()).thenReturn(storage);
        ActorMindService service = service(new DisabledLanguageModel());
        UUID player = UUID.randomUUID();

        assertTrue(service.state().models().isEmpty());
        assertTrue(service.explainSpend(player, UUID.randomUUID()).isEmpty());
        assertEquals(service.describeSpend(Optional.of(player)), service.spendReport(Optional.of(player)).lines());
    }

    private ActorMindService service(LanguageModel model) {
        return new ActorMindService(contexts, memory, model, () -> false, 5, actor -> {
            throw new AssertionError("no resident is read");
        });
    }
}
