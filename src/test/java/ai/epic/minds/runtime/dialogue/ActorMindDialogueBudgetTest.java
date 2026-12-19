package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.ActorContextReader;
import ai.epic.minds.llm.LanguageModel;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.ClaudeSettings;
import ai.epic.minds.llm.ChatAdmissionLimits;
import ai.epic.minds.llm.SmokeAllowanceModel;
import ai.epic.minds.runtime.budget.InferenceBudget;
import ai.epic.minds.runtime.budget.SpendLimits;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.DurableActorMemory;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises final dialogue budgeting through real mind and session lifecycle owners.
 * Provider and memory are in-process fakes; no sockets, SQL, Paper, model or worker is started.
 * Queued callbacks make publication deterministic while checking that large escaped history
 * neither poisons later turns nor resets a session. Mutable resident fixtures, whose trade label
 * fills the role text, prove selection uses the generation-time profile; original recalled memory
 * and published receipts stay intact.
 */
final class ActorMindDialogueBudgetTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final Instant time = Instant.parse("2026-10-12T12:00:00Z");
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(8);
    private final DurableActorMemory memory = mock(DurableActorMemory.class);
    private final ActorContextReader contexts = mock(ActorContextReader.class);
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<ActorMemoryEntry> recalled = new ArrayList<>();
    private VillagerMindContext resident = resident(character, "Farmer");
    private ActorMindService minds;
    private LanguageModel model;
    private ActorContext currentCore;
    private Binding binding;

    @BeforeEach
    void currentActorAndFakeProvider() {
        ActorContext context = mock(ActorContext.class);
        currentCore = context;
        ActorSnapshot snapshot = mock(ActorSnapshot.class);
        when(snapshot.actorId()).thenReturn(new ActorId(actor));
        when(context.actor()).thenReturn(snapshot);
        when(context.physical()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        when(context.hunger()).thenReturn(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unbound", "No body."));
        when(contexts.surroundings(any())).thenReturn(ApiResult.failure(
                ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Not captured in this test."));
        when(contexts.capture(new ActorId(actor))).thenReturn(ApiResult.success(context));
        when(memory.bind(any(), any())).thenAnswer(call -> bindings.bind(call.getArgument(0), call.getArgument(1)));
        when(memory.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(memory.unbind(any())).thenAnswer(call -> bindings.unbind(call.getArgument(0)));
        when(memory.recall(any(), anyInt(), any())).thenAnswer(call -> CompletableFuture.completedFuture(List.copyOf(recalled)));
        when(memory.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        model = request -> {
            assertTrue(main.get());
            requests.add(request);
            assertTrue(request.promptCharacters() <= LanguageModelRequest.MAX_PROMPT_CHARACTERS);
            return CompletableFuture.completedFuture(LanguageModelResult.completed(request, ">".repeat(1024)));
        };
        minds = new ActorMindService(contexts, memory, model, main::get, 4, ignored -> ApiResult.success(resident));
        binding = minds.bind(actor).value().orElseThrow();
    }

    @AfterEach
    void closeOwners() {
        minds.closeAsync().join();
    }

    @Test
    void repeatedEscapedTurnsContinueAndRetainedHistoryReturnsWhenProfileShrinks() {
        // Set the pressure from four actual escaped pairs so changing the role or its traits
        // does not change whether zero, a few or every turn fits.
        String input = "<".repeat(512);
        var observed = ObservedBodyContext.of(currentCore, contexts.surroundings(new ActorId(actor)));
        observed.add("policy_intent", resident.policyIntent().project(character, currentCore));
        int fourPairs = characters(PlayerDialogueGrounding.ground(prompt(binding, input, history()),
                resident(character, "="), observed));
        resident = resident(character, "=".repeat(1 + LanguageModelRequest.MAX_PROMPT_CHARACTERS - fourPairs));
        for (int index = 0; index < 8; index++) {
            recalled.add(new ActorMemoryEntry(actor, character,
                    new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, time),
                    "<".repeat(250), time));
        }
        List<ActorMemoryEntry> original = List.copyOf(recalled);
        ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
        List<String> sent = new ArrayList<>();
        DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
        PlayerDialoguePort port = new PlayerDialoguePort() {
            @Override
            public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
                return ApiResult.success(target);
            }

            @Override
            public boolean publish(DialogueTarget expected, String text) {
                assertEquals(target, expected);
                sent.add(text);
                return true;
            }

            @Override
            public Presence presence(DialogueTarget ignored) {
                return Presence.PRESENT;
            }

            @Override
            public void notice(UUID playerId, String text) {
            }
        };
        ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
        PlayerDialogueService dialogue = new PlayerDialogueService(minds, port, callbacks::add, main::get,
                Clock.fixed(time, ZoneOffset.UTC), new PlayerDialogueSettings(true, 4, 4, 6), writer,
                new ConversationHolds(java.util.Optional::empty, main::get, callbacks::add, line -> { }), ConversationActions.none(), TurnKnowledge.plain(), line -> { });
        try {
            for (int index = 0; index < 8; index++) {
                CompletableFuture<DialogueTurnResult> turn = dialogue.say(player, entity, input);
                while (!callbacks.isEmpty()) {
                    callbacks.remove().run();
                }
                assertEquals(DialogueTurnResult.Status.PUBLISHED, turn.join().status());
                assertEquals(input, requests.get(index).input());
                assertTrue(requests.get(index).instruction().startsWith("You are Bob, a villager"));
            }
            int limited = requests.getLast().history().size() / 2;
            assertTrue(limited > 0 && limited < 7, "Large profile should fit between one and six earlier turns, fit " + limited);
            resident = resident(character, "Farmer");
            CompletableFuture<DialogueTurnResult> next = dialogue.say(player, entity, "Continue, Bob.");
            while (!callbacks.isEmpty()) {
                callbacks.remove().run();
            }
            assertEquals(DialogueTurnResult.Status.PUBLISHED, next.join().status());
            assertEquals(8, requests.getLast().history().size() / 2, "Every retained turn returns once there is room.");
            assertEquals(9, sent.size());
            assertEquals(original, recalled);
            verify(memory, never()).unbind(any());
            verify(memory, times(2)).bind(actor, character); // Initial fixture and one dialogue session.
        } finally {
            dialogue.close();
        }
    }

    @Test
    void configuredSoftReplyGuidanceReachesActualGenerationWithoutTruncatingTheReply() {
        minds.closeAsync().join();
        minds = new ActorMindService(contexts, memory, model, main::get, 4,
                ignored -> ApiResult.success(resident), InferenceBudget.unmetered(), new ReplyLength(1, 2, 80));
        binding = minds.bind(actor).value().orElseThrow();
        var result = minds.generateDialogue(binding, englishPrompt("Please tell me the complete terms.", List.of())).join();
        assertEquals(LanguageModelResult.Status.COMPLETED, result.status());
        assertTrue(requests.getFirst().instruction().contains("about 80 characters"));
        assertTrue(requests.getFirst().instruction().contains("price and consent terms whole"));
        assertEquals(">".repeat(1024), result.text(), "Soft guidance never truncates a completed provider result");
        assertEquals(256, requests.getFirst().maxOutputTokens());
        assertEquals(1, requests.size());
    }

    @Test
    void generationUsesProfileCapturedAfterThePromptWasPrepared() {
        PlayerDialoguePrompt prompt = prompt(binding, "Current question", history());
        // Sized from the request itself, so a longer role text or a wordier nature cannot move the
        // outcome: the profile leaves room for two and a half of the four turns.
        int alone = characters(PlayerDialogueGrounding.ground(prompt(binding, "Current question", List.of()),
                resident(character, "x")));
        int withAllFour = characters(PlayerDialogueGrounding.ground(prompt, resident(character, "x")));
        int profile = LanguageModelRequest.MAX_PROMPT_CHARACTERS - alone - (withAllFour - alone) * 5 / 8;
        resident = resident(character, "<".repeat(profile));

        assertEquals(LanguageModelResult.Status.COMPLETED, minds.generateDialogue(binding, prompt).join().status());

        LanguageModelRequest sent = requests.getFirst();
        assertTrue(sent.instruction().contains("<".repeat(profile)), "The profile read at generation is the one sent.");
        assertEquals(prompt.turnId(), sent.requestId());
        assertEquals(prompt.input(), sent.input());
        int kept = sent.history().size() / 2;
        assertTrue(kept >= 1 && kept < 4, "Some whole turns fit beside that profile, not all four: " + kept);
        assertEquals(4, prompt.recentTurns().size());
    }

    @Test
    void oversizedMandatoryProfileIsUnavailableWithoutContactingProvider() {
        resident = resident(character, "x".repeat(LanguageModelRequest.MAX_PROMPT_CHARACTERS));

        LanguageModelResult result = minds.generateDialogue(binding, prompt(binding, "Hi", history())).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertEquals("", result.text());
        assertTrue(requests.isEmpty());
        assertTrue(minds.isCurrent(binding));
    }

    @Test
    void fullWireCapFitsNewestWholeEnglishHistoryBeforeTheOneProviderAdmission() {
        var settings = new ClaudeSettings("claude-haiku-5-5", "offline-unused-key", ClaudeSettings.Effort.LOW, false,
                new ChatAdmissionLimits(1, 0, Duration.ofSeconds(10), Duration.ofSeconds(1)),
                2048, 1024, Duration.ofSeconds(1), 131072).withPromptCaching(true);
        List<PublishedDialogue> turns = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            turns.add(new PublishedDialogue(UUID.randomUUID(), actor, character, player, "Interface",
                    "Question " + index + " about the village. ".repeat(20), "Answer " + index + " about the village. ".repeat(45), time.plusSeconds(index)));
        }
        String input = "What happened since our last conversation?";
        var observed = ObservedBodyContext.of(currentCore, contexts.surroundings(new ActorId(actor)));
        observed.add("policy_intent", resident.policyIntent().project(resident.characterId(), currentCore));
        var one = PlayerDialogueGrounding.ground(englishPrompt(input, turns.subList(3, 4)), resident, observed);
        var two = PlayerDialogueGrounding.ground(englishPrompt(input, turns.subList(2, 4)), resident, observed);
        long oneCost = settings.pricing().worstCaseNanoUsd(settings.protocol().encode(one)
                .getBytes(StandardCharsets.UTF_8).length + 512L, settings.maxOutputTokens(one.intent()));
        long twoCost = settings.pricing().worstCaseNanoUsd(settings.protocol().encode(two)
                .getBytes(StandardCharsets.UTF_8).length + 512L, settings.maxOutputTokens(two.intent()));
        assertTrue(twoCost > oneCost);
        long cap = oneCost + (twoCost - oneCost) / 2;
        var open = SpendLimits.unlimited();
        var limits = new SpendLimits(new SpendLimits.Limit(cap, cap, 1), open.player(), open.actor(), false);
        var budget = new InferenceBudget(limits, List.of(), settings.pricing(), settings::maxOutputTokens,
                settings.protocol()::encode, Clock.fixed(time, ZoneOffset.UTC),
                increments -> CompletableFuture.completedFuture(null), Logger.getAnonymousLogger());
        AtomicInteger smokeReservations = new AtomicInteger();
        var guarded = new SmokeAllowanceModel(model, id -> CompletableFuture.completedFuture(smokeReservations.incrementAndGet() == 1));
        minds.closeAsync().join();
        minds = new ActorMindService(contexts, memory, guarded, main::get, 4,
                ignored -> ApiResult.success(resident), budget);
        binding = minds.bind(actor).value().orElseThrow();
        PlayerDialoguePrompt prompt = englishPrompt(input, turns);
        assertEquals(8, PlayerDialogueGrounding.ground(prompt, resident, observed).history().size(),
                "All history fits the existing character bound; the money allowance is tighter");

        var result = minds.generateDialogue(binding, prompt).join();

        assertEquals(LanguageModelResult.Status.COMPLETED, result.status());
        assertEquals(1, requests.size());
        assertEquals(1, smokeReservations.get(), "Fit probes must not consume the irreversible allowance");
        var sent = requests.getFirst();
        assertEquals(2, sent.history().size());
        assertTrue(sent.history().getFirst().content().contains(turns.getLast().playerText()));
        assertEquals(one.instruction(), sent.instruction());
        assertEquals(one.context(), sent.context());
        assertEquals(one.setting(), sent.setting());
        assertEquals(input, sent.input());
        assertEquals(prompt.turnId(), sent.requestId());
        assertEquals(actor, sent.actorId());
        assertEquals(4, prompt.recentTurns().size(), "Sources remain retained, never rewritten by fitting");
    }

    @Test
    void mandatoryGroundingAboveTheCapKeepsCurrentInputAndRefusesWithoutSmokeOrProvider() {
        var settings = new ClaudeSettings("claude-haiku-5-5", "offline-unused-key", ClaudeSettings.Effort.LOW, false,
                new ChatAdmissionLimits(1, 0, Duration.ofSeconds(10), Duration.ofSeconds(1)),
                2048, 1024, Duration.ofSeconds(1), 131072).withPromptCaching(true);
        String input = "This current question must never be shortened to make a paid request fit.";
        var observed = ObservedBodyContext.of(currentCore, contexts.surroundings(new ActorId(actor)));
        observed.add("policy_intent", resident.policyIntent().project(resident.characterId(), currentCore));
        var mandatory = PlayerDialogueGrounding.ground(englishPrompt(input, List.of()), resident, observed);
        long cost = settings.pricing().worstCaseNanoUsd(settings.protocol().encode(mandatory)
                .getBytes(StandardCharsets.UTF_8).length + 512L, settings.maxOutputTokens(mandatory.intent()));
        var open = SpendLimits.unlimited();
        var limits = new SpendLimits(new SpendLimits.Limit(cost - 1, cost - 1, 1), open.player(), open.actor(), false);
        var budget = new InferenceBudget(limits, List.of(), settings.pricing(), settings::maxOutputTokens,
                settings.protocol()::encode, Clock.fixed(time, ZoneOffset.UTC),
                increments -> CompletableFuture.completedFuture(null), Logger.getAnonymousLogger());
        AtomicInteger smokeReservations = new AtomicInteger();
        var guarded = new SmokeAllowanceModel(model, id -> CompletableFuture.completedFuture(smokeReservations.incrementAndGet() == 1));
        minds.closeAsync().join();
        minds = new ActorMindService(contexts, memory, guarded, main::get, 4,
                ignored -> ApiResult.success(resident), budget);
        binding = minds.bind(actor).value().orElseThrow();
        var prompt = englishPrompt(input, history());

        var result = minds.generateDialogue(binding, prompt).join();

        assertEquals(LanguageModelResult.Status.UNAVAILABLE, result.status());
        assertEquals("spend_server_day", result.reason());
        assertEquals(0, smokeReservations.get());
        assertTrue(requests.isEmpty());
        assertEquals(input, prompt.input());
        assertTrue(minds.isCurrent(binding));
    }

    private PlayerDialoguePrompt englishPrompt(String input, List<PublishedDialogue> turns) {
        var base = prompt(binding, input, turns);
        var village = new com.google.gson.JsonObject();
        village.addProperty("what_you_know", "Village news. ".repeat(80));
        return new PlayerDialoguePrompt(binding, base.turnId(), player, "Interface", input, base.memories(), turns,
                base.actions(), Optional.of(village), Optional.empty(), false);
    }

    @Test
    void offThreadReplacementAndMismatchedTokensCannotSubmitDialogue() {
        PlayerDialoguePrompt prompt = prompt(binding, "Hi", history());
        main.set(false);
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, minds.generateDialogue(binding, prompt).join().status());
        main.set(true);
        Binding other = bindings.bind(UUID.randomUUID(), UUID.randomUUID());
        assertThrows(IllegalArgumentException.class, () -> minds.generateDialogue(other, prompt));
        resident = resident(UUID.randomUUID(), "Farmer");
        assertEquals(LanguageModelResult.Status.UNAVAILABLE, minds.generateDialogue(binding, prompt).join().status());
        assertFalse(minds.isCurrent(binding));
        assertTrue(requests.isEmpty());
    }

    /** The size of a request as the prompt bound counts it. */
    private static int characters(LanguageModelRequest request) {
        return Math.toIntExact(request.promptCharacters());
    }

    private PlayerDialoguePrompt prompt(Binding owner, String input, List<PublishedDialogue> history) {
        return PlayerDialogueGrounding.dialogue(owner, UUID.randomUUID(), player, "Sam", input, recalled, history);
    }

    private List<PublishedDialogue> history() {
        List<PublishedDialogue> turns = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            turns.add(new PublishedDialogue(UUID.randomUUID(), actor, character, player, "Sam",
                    "<".repeat(512), ">".repeat(1024), time.plusSeconds(index)));
        }
        return turns;
    }

    /** A resident whose trade label, which the role text carries, has the given size. */
    private VillagerMindContext resident(UUID identity, String tradeLabel) {
        return new VillagerMindContext(actor, identity, "Bob", "farmer", "male", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed", tradeLabel, List.of(),
                VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
    }
}
