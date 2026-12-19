package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks optional dialogue selection against the whole request's UTF-16 budget.
 *
 * <p>These pure tests preserve the mandatory role text and input, prioritize newest contiguous
 * conversation turns over repository-ordered memory, and distinguish original character counts from
 * JSON escaping and Unicode representation. Exact-boundary fixtures expand only a captured
 * profile's trade label, which the role text carries once and unescaped; no instruction constant
 * or selection implementation is copied into the tests. Immutable records and bindings are the
 * only state: no server, worker, database or model runs.
 */
final class PlayerDialogueBudgetTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID PLAYER = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID TURN = UUID.fromString("8cc83d3d-35e2-45a5-a277-7a152cf09b4c");
    private static final Instant NOW = Instant.parse("2026-10-12T16:00:00Z");
    private final Binding binding = new ActorMemoryBindings(1).bind(ACTOR, CHARACTER);

    @Test
    void maximumLengthHistoryIsReducedWithoutChangingRetainedSources() {
        List<PublishedDialogue> turns = new ArrayList<>();
        List<ActorMemoryEntry> memories = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            turns.add(turn(index, "<".repeat(512), ">".repeat(1024)));
        }
        for (int index = 0; index < 8; index++) {
            memories.add(memory(index, "&".repeat(320)));
        }

        LanguageModelRequest request = ground(prompt("<".repeat(512), memories, turns), resident("=".repeat(15_000)));

        assertTrue(size(request) <= LanguageModelRequest.MAX_PROMPT_CHARACTERS);
        int selected = request.history().size() / 2;
        assertTrue(selected > 0 && selected < 12, "The profile leaves room for some whole turns, not all twelve.");
        for (int index = 0; index < selected; index++) {
            assertEquals("<".repeat(512), said(request, index * 2, "input"));
            assertEquals(">".repeat(1024), said(request, index * 2 + 1, "text"));
        }
        JsonArray remembered = remembered(request);
        for (int index = 0; index < remembered.size(); index++) {
            assertEquals("&".repeat(320), remembered.get(index).getAsString());
        }
        assertTrue(remembered.size() * 320 <= PlayerDialogueGrounding.MAX_MEMORY_CHARACTERS);
        assertEquals("<".repeat(512), request.input());
    }

    @Test
    void quotesBackslashesHtmlAndEnglishTextRemainExactAtSourceLimits() {
        String special = "\"\\<>&='English";
        String input = "i".repeat(512 - special.length()) + special;
        String reply = "r".repeat(1024 - special.length()) + special;
        String summary = "m".repeat(320 - special.length()) + special;
        PlayerDialoguePrompt prompt = PlayerDialogueGrounding.dialogue(binding, TURN, PLAYER,
                "n".repeat(64 - special.length()) + special, input, List.of(memory(0, summary)),
                List.of(turn(0, input, reply)));

        LanguageModelRequest request = ground(prompt, resident("Farmer"));

        assertEquals(input, request.input());
        assertEquals("the visitor", context(request).get("speaking_with").getAsString());
        assertFalse(request.context().contains(prompt.playerName().substring(0, 20)),
                "The account name is not a name the resident was given, so it is not in the request.");
        assertEquals(input, said(request, 0, "input"));
        assertEquals(reply, said(request, 1, "text"));
        assertEquals(summary, remembered(request).get(0).getAsString());
        assertFalse(request.instruction().contains(special), "What a player wrote never enters the system text.");
        assertFalse(request.context().contains("\\u0027") || request.history().toString().contains("\\u003c"),
                "Text reaches the model without HTML escapes.");
        assertTrue(size(request) <= LanguageModelRequest.MAX_PROMPT_CHARACTERS);
    }

    @Test
    void exactFinalUtf16BoundarySucceedsAndOneAdditionalMandatoryUnitFails() {
        PlayerDialoguePrompt prompt = prompt("p".repeat(512), List.of(), List.of());
        VillagerMindContext exactProfile = fillingBudget(prompt, "Farmer Mason");
        LanguageModelRequest request = ground(prompt, exactProfile);
        LanguageModelRequest ordinary = ground(prompt, resident("Farmer Mason"));

        assertEquals(LanguageModelRequest.MAX_PROMPT_CHARACTERS, size(request));
        assertEquals(ordinary.context(), request.context());
        assertEquals(ordinary.input(), request.input());
        assertEquals(ordinary.actorId(), request.actorId());
        assertEquals(ordinary.requestId(), request.requestId());
        assertEquals(ordinary.intent(), request.intent());
        assertEquals(ordinary.maxOutputTokens(), request.maxOutputTokens());
        assertThrows(IllegalArgumentException.class,
                () -> ground(prompt, resident(exactProfile.professionLabel() + "x")));
        assertTrue(request.history().isEmpty());
        assertEquals(0, remembered(request).size());
    }

    @Test
    void newestTurnHasBudgetPriorityOverOlderConversationAndEveryMemory() {
        PublishedDialogue oldest = turn(0, "older question", "older reply");
        PublishedDialogue newest = turn(1, "newest question", "newest reply");
        VillagerMindContext constrained = fillingBudget(prompt("Hi", List.of(), List.of(newest)), "Farmer");

        LanguageModelRequest request = ground(prompt("Hi", List.of(memory(0, "salient durable memory")),
                List.of(oldest, newest)), constrained);

        assertEquals(LanguageModelRequest.MAX_PROMPT_CHARACTERS, size(request));
        assertEquals(2, request.history().size());
        assertEquals("newest question", said(request, 0, "input"));
        assertEquals("newest reply", said(request, 1, "text"));
        assertEquals(0, remembered(request).size());
    }

    @Test
    void historySelectionStopsAtFirstNonfittingTurnWithoutSkippingToSmallOlderTurn() {
        PublishedDialogue oldest = turn(0, "old", "old");
        PublishedDialogue middle = turn(1, "<".repeat(512), ">".repeat(1024));
        PublishedDialogue newest = turn(2, "new", "new");
        VillagerMindContext constrained = fillingBudget(prompt("Hi", List.of(), List.of(oldest, newest)), "Farmer");

        LanguageModelRequest request = ground(prompt("Hi", List.of(), List.of(oldest, middle, newest)), constrained);

        assertEquals(2, request.history().size());
        assertEquals("new", said(request, 0, "input"));
        assertTrue(size(request) < LanguageModelRequest.MAX_PROMPT_CHARACTERS);
        assertEquals(LanguageModelRequest.MAX_PROMPT_CHARACTERS,
                size(ground(prompt("Hi", List.of(), List.of(oldest, newest)), constrained)));
    }

    @Test
    void memorySelectionKeepsRepositoryPrefixRatherThanSkippingLargeNewestEntry() {
        ActorMemoryEntry newest = memory(0, "<".repeat(320));
        ActorMemoryEntry older = memory(1, "small older memory");
        VillagerMindContext constrained = fillingBudget(prompt("Hi", List.of(older), List.of()), "Farmer");

        LanguageModelRequest request = ground(prompt("Hi", List.of(newest, older), List.of()), constrained);

        assertEquals(0, remembered(request).size());
        assertEquals(LanguageModelRequest.MAX_PROMPT_CHARACTERS,
                size(ground(prompt("Hi", List.of(older), List.of()), constrained)));
        assertTrue(size(request) < LanguageModelRequest.MAX_PROMPT_CHARACTERS);
    }

    @Test
    void selectionDoesNotMutateInputsAndPromptOwnsImmutableSourceSnapshots() {
        List<ActorMemoryEntry> memories = new ArrayList<>(List.of(memory(0, "first memory")));
        List<PublishedDialogue> turns = new ArrayList<>(List.of(turn(0, "question", "reply")));
        PlayerDialoguePrompt prompt = prompt("Hi", memories, turns);
        LanguageModelRequest first = ground(prompt, resident("Farmer"));

        assertEquals(prompt.memories().remembered(), memories);
        assertEquals(prompt.recentTurns(), turns);
        memories.clear();
        turns.clear();
        assertEquals(first, ground(prompt, resident("Farmer")));
        assertThrows(UnsupportedOperationException.class, () -> prompt.memories().remembered().clear());
        assertThrows(UnsupportedOperationException.class, () -> prompt.recentTurns().clear());
        assertThrows(UnsupportedOperationException.class, () -> first.history().clear());
    }

    @Test
    void finalGroundingRejectsAnotherCapturedCharacterEvenWhenActorIsUnchanged() {
        PlayerDialoguePrompt prompt = prompt("Hi", List.of(), List.of());
        VillagerMindContext replacement = new VillagerMindContext(ACTOR, UUID.randomUUID(), "Bob", "farmer",
                "male", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");

        assertThrows(IllegalArgumentException.class, () -> ground(prompt, replacement));
    }

    private PlayerDialoguePrompt prompt(String input, List<ActorMemoryEntry> memories, List<PublishedDialogue> turns) {
        return PlayerDialogueGrounding.dialogue(binding, TURN, PLAYER, "Sam", input, memories, turns);
    }

    private static LanguageModelRequest ground(PlayerDialoguePrompt prompt, VillagerMindContext resident) {
        return PlayerDialogueGrounding.ground(prompt, resident);
    }

    /** A resident whose trade label is padded until this prompt's request is exactly at the budget. */
    private static VillagerMindContext fillingBudget(PlayerDialoguePrompt prompt, String tradeLabel) {
        // Measure with padding already present so the role-specific voice stays the same as the label grows.
        String paddedLabel = tradeLabel + "x";
        int available = LanguageModelRequest.MAX_PROMPT_CHARACTERS - size(ground(prompt, resident(paddedLabel)));
        assertTrue(available >= 0);
        return resident(paddedLabel + "x".repeat(available));
    }

    private static int size(LanguageModelRequest request) {
        return Math.toIntExact(request.promptCharacters());
    }

    private static JsonObject context(LanguageModelRequest request) {
        return JsonParser.parseString(request.context()).getAsJsonObject();
    }

    private static JsonArray remembered(LanguageModelRequest request) {
        return context(request).getAsJsonArray("mention_only_if_it_comes_up_you_remember");
    }

    /** The text of one history turn, read back out of its wire form. */
    private static String said(LanguageModelRequest request, int index, String field) {
        return JsonParser.parseString(request.history().get(index).content()).getAsJsonObject().get(field).getAsString();
    }

    /** The role text carries the trade label once and unescaped, so each character costs one unit. */
    private static VillagerMindContext resident(String tradeLabel) {
        return new VillagerMindContext(ACTOR, CHARACTER, "Bob", "farmer", "male", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed", tradeLabel, List.of(),
                VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
    }

    private static ActorMemoryEntry memory(int index, String summary) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(0, index + 1),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOW), summary, NOW);
    }

    private static PublishedDialogue turn(int index, String input, String reply) {
        return new PublishedDialogue(new UUID(1, index), ACTOR, CHARACTER, PLAYER, "Sam", input, reply,
                NOW.plusSeconds(index));
    }
}
