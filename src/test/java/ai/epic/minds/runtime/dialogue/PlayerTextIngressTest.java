package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import ai.epic.minds.runtime.text.PlayerText;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Disallowed escaped inputs exercise rejection/filtering, not a non-English dialogue feature. */
final class PlayerTextIngressTest {
    @Test
    void onePolicyRetainsOnlyPrintableAsciiWithoutTransliteration() {
        assertEquals("Hello, Caf! 123 ~", PlayerText.filtered("Hello, Caf\u00e9\ud83d\udd12\u4e00! 123 ~\t\n\u007f"));
        String allowed = java.util.stream.IntStream.rangeClosed(0x20, 0x7e)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        assertEquals(allowed, PlayerText.filtered(allowed));
        assertEquals("", PlayerText.filtered("\ud800\u0000\u00e9\u4e00\ud83d\udd12"));
    }

    @Test
    void emptiedInputExplainsWhyBeforeAnyRecallProviderOrMemoryWork() {
        Fixture fixture = new Fixture();
        var result = fixture.service.say(fixture.player, fixture.entity, "\ud83d\udd12\u4e00").join();
        assertEquals("dialogue_input_filtered_empty", result.reason());
        assertTrue(fixture.requests.isEmpty());
        assertTrue(fixture.said.isEmpty());
        verifyNoInteractions(fixture.minds, fixture.writer);
    }

    @Test
    void filteredNameReachesPromptReceiptAndRecollectionWithoutASecondRequest() {
        Fixture fixture = new Fixture();
        String raw = "Hello! My name is Caf\u00e9\ud83d\udd12. What are you doing?";
        String admitted = "Hello! My name is Caf. What are you doing?";
        var turn = fixture.service.say(fixture.player, fixture.entity, raw);
        fixture.drain();
        assertEquals(admitted, fixture.requests.getFirst().input());
        assertEquals(List.of(admitted), fixture.said);
        assertFalse(fixture.requests.getFirst().input().contains("\u00e9"));
        fixture.reply("Hello, Caf.");
        var receipt = turn.join().receipt().orElseThrow();
        assertEquals(admitted, receipt.playerText());
        assertEquals("Caf", ConversationMemoryPrompt.accepted(
                "{\"memories\":[],\"opinion\":\"\",\"name\":\"Caf\"}", List.of(receipt), "Pearl").name());
        assertEquals("", ConversationMemoryPrompt.accepted(
                "{\"memories\":[],\"opinion\":\"\",\"name\":\"Caf\u00e9\"}", List.of(receipt), "Pearl").name());
        fixture.service.end(fixture.player);
        verify(fixture.writer).remember(eq(fixture.target), eq(List.of(receipt)), any());
        assertEquals(1, fixture.requests.size());
    }

    @Test
    void directPlayerPromptAndLegacyPlayerHistoryUseTheSameFilter() {
        Fixture fixture = new Fixture();
        var binding = new ActorMemoryBindings(2).bind(fixture.actor, fixture.character);
        var old = new PublishedDialogue(UUID.randomUUID(), fixture.actor, fixture.character, fixture.player,
                "Interface", "My name is Caf\u00e9.", "Hello \u2014 friend.", Instant.EPOCH);
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), fixture.player, "Interface",
                "Hello \ud83d\udd12 there.", List.of(), List.of(old));
        var request = PlayerDialogueGrounding.ground(prompt, fixture.resident);
        assertEquals("Hello  there.", request.input());
        assertTrue(request.history().getFirst().content().contains("My name is Caf."));
        assertTrue(request.history().getLast().content().contains("\u2014"), "Resident words are not filtered");
    }

    @Test
    void playerGivenNameProjectionsAndKnownNameRemoveUnsupportedCharactersOnly() {
        UUID known = UUID.randomUUID();
        UUID empty = UUID.randomUUID();
        var names = new TurnMemories.Names(Optional.of("Caf\u00e9"), List.of("Old\u00e9", "\ud83d\udd12"),
                Map.of(known, "Rose\u00e9", empty, "\u4e00"));
        assertEquals(Optional.of("Caf"), names.ofThisOne());
        assertEquals(List.of("Old"), names.earlier());
        assertEquals(Map.of(known, "Rose"), names.ofOthers());
        var held = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(), Optional.of("Caf\u00e9"),
                Map.of(), Optional.empty(), List.of());
        assertEquals(Optional.of("Caf"), held.name());
    }

    @Test
    void residentStagesAndModelRepliesAreNotFiltered() {
        Fixture fixture = new Fixture();
        var binding = new ActorMemoryBindings(2).bind(fixture.actor, fixture.character);
        var stage = new PlayerDialoguePrompt(binding, UUID.randomUUID(), fixture.player, "Interface",
                "A resident stage \u2014 unchanged.", TurnMemories.NONE, List.of(), Optional.empty(), Optional.empty(),
                Optional.empty(), false, Optional.empty(), Optional.empty(), Optional.empty(), false);
        assertEquals(stage.input(), stage.lean().input());
        assertTrue(PlayerDialogueGrounding.ground(stage, fixture.resident).input().contains("\u2014"));
        var turn = fixture.service.say(fixture.player, fixture.entity, "Hello.");
        fixture.drain();
        fixture.reply("Hello \u2014 friend.");
        assertEquals("Hello \u2014 friend.", turn.join().receipt().orElseThrow().residentText());
    }

    private static final class Fixture implements PlayerDialoguePort {
        final UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID(), entity = UUID.randomUUID();
        final DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Interface", "Pearl");
        final ActorMindService minds = mock(ActorMindService.class);
        final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
        final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
        final List<LanguageModelRequest> requests = new ArrayList<>();
        final List<String> said = new ArrayList<>(), notices = new ArrayList<>();
        final CompletableFuture<LanguageModelResult> pending = new CompletableFuture<>();
        final VillagerMindContext resident = new VillagerMindContext(actor, character, "Pearl", "farmer", "female",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        final PlayerDialogueService service;

        Fixture() {
            var bindings = new ActorMemoryBindings(2);
            var binding = bindings.bind(actor, character);
            when(minds.bind(actor)).thenReturn(ApiResult.success(binding));
            when(minds.captureResident(binding)).thenReturn(ApiResult.success(resident));
            when(minds.isCurrent(binding)).thenReturn(true);
            when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
            when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
                requests.add(PlayerDialogueGrounding.ground(call.getArgument(1), resident));
                return pending;
            });
            service = new PlayerDialogueService(minds, this, callbacks::add, () -> true,
                    Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), new PlayerDialogueSettings(true, 2, 2, 6), writer,
                    new ConversationHolds(Optional::empty, () -> true, callbacks::add, line -> { }),
                    ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        }

        void drain() { while (!callbacks.isEmpty()) { callbacks.removeFirst().run(); } }
        void reply(String text) { pending.complete(LanguageModelResult.completed(requests.getFirst(), text)); drain(); }
        public ApiResult<DialogueTarget> capture(UUID playerId, UUID body) { return ApiResult.success(target); }
        public boolean publish(DialogueTarget expected, String text) { return true; }
        public Presence presence(DialogueTarget expected) { return Presence.PRESENT; }
        public void notice(UUID playerId, String text) { notices.add(text); }
        public void said(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants) { said.add(text); }
    }
}
