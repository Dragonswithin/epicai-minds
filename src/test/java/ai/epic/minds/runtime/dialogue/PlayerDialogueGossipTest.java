package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Proves, through the real dialogue service, {@link TurnKnowledge} and grounding step, that what
 * one player told a resident reaches another player's request only as that resident's nature
 * allows: nothing for one that never gossips, everything marked for one that cannot keep a
 * secret, no confidence for one that can, and nothing for anyone once the operator switches
 * sharing off. Another player's blow reaches the request only as the mood it left
 * ({@link LingeringMood}), with nothing of the blow itself.
 *
 * <p>Each resident is a character whose drawn nature has the levels the test names, found by
 * trying identities in order, so the nature is the production one and not a stand-in. The mind
 * service is a mock whose recall returns the test's memories and whose generation records the
 * grounded request; the whole request text is searched, not only the key the memory should be
 * under. No model is asked: what a model then says with a memory in front of it is the paid
 * evaluation's subject.
 */
final class PlayerDialogueGossipTest {
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private static final String WOOL = "Ana told me wool is dear this year.";
    private static final String HOARD = "Ana told me in confidence that her hoard is under the old oak.";
    private static final String MAPMAKER = "Sam told me he is a mapmaker from Larkspur.";

    private final ActorMindService minds = mock(ActorMindService.class);
    private final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    private final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    private final List<String> log = new ArrayList<>();
    private final UUID actor = UUID.randomUUID();
    private final UUID entity = UUID.randomUUID();
    private final List<ActorMemoryEntry> recalled = new ArrayList<>();
    private UUID character;
    private PlayerDialogueService service;

    @Test
    void aResidentThatNeverGossipsHasNothingOfAnotherPlayerInItsRequestAndCanOnlyDecline() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        remember(ANA, WOOL, "trade", false);
        remember(ANA, HOARD, "trade", true);
        remember(SAM, MAPMAKER, "personal", false);

        LanguageModelRequest request = say(SAM, "What has Ana been telling you?");

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals(MAPMAKER, context.getAsJsonArray("mention_only_if_it_comes_up_you_remember").get(0).getAsString());
        assertTrue(context.get("you_know_more_of_others_that_you_keep_to_yourself").getAsBoolean());
        assertFalse(context.has("mention_only_if_asked_what_you_know_of_others"));
        assertFalse(context.has("known_of_others_which_you_enjoy_passing_on"));
        assertFalse(everythingSent(request).contains("wool is dear"));
        assertFalse(everythingSent(request).contains("old oak"), "no wording can talk a model out of what it never saw");
        assertEquals(List.of("Resident gossip: passed=0 in_confidence=0 withheld=2 for_pay=0 bought=0 silent=0 character=" + character + " actor="
                + actor + " player=" + SAM), log);
    }

    @Test
    void aGreatGossipThatCannotKeepASecretPassesBothOnAndKnowsWhichWasAConfidence() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH
                && nature.level(Trait.DISCRETION) == Level.VERY_LOW, true);
        remember(ANA, WOOL, "trade", false);
        remember(ANA, HOARD, "trade", true);

        LanguageModelRequest request = say(SAM, "Any news?");

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        JsonArray known = context.getAsJsonArray("known_of_others_which_you_enjoy_passing_on");
        assertEquals("{\"known\":\"" + WOOL + "\"}", known.get(0).toString());
        assertEquals("{\"known\":\"" + HOARD + "\",\"a_confidence_you_let_slip\":true}", known.get(1).toString());
        assertFalse(context.has("you_know_more_of_others_that_you_keep_to_yourself"));
        assertEquals(0, context.getAsJsonArray("mention_only_if_it_comes_up_you_remember").size(),
                "what Ana said is never passed off as the resident's own memory of Sam");
        assertFalse(everythingSent(request).contains(ANA.toString()));
        assertEquals(List.of("Resident gossip: passed=2 in_confidence=1 withheld=0 for_pay=0 bought=0 silent=0 character=" + character + " actor="
                + actor + " player=" + SAM), log);
    }

    @Test
    void aGreatGossipThatKeepsConfidencesPassesOnOnlyWhatWasNotOne() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH
                && nature.level(Trait.DISCRETION).compareTo(Level.MIDDLE) >= 0, true);
        remember(ANA, WOOL, "trade", false);
        remember(ANA, HOARD, "trade", true);

        LanguageModelRequest request = say(SAM, "Any news?");

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals(1, context.getAsJsonArray("known_of_others_which_you_enjoy_passing_on").size());
        assertTrue(context.get("you_know_more_of_others_that_you_keep_to_yourself").getAsBoolean());
        assertTrue(everythingSent(request).contains("wool is dear"));
        assertFalse(everythingSent(request).contains("old oak"));
    }

    @Test
    void withSharingSwitchedOffEvenAGreatGossipPassesNothingOn() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH
                && nature.level(Trait.DISCRETION) == Level.VERY_LOW, false);
        remember(ANA, WOOL, "trade", false);
        remember(ANA, HOARD, "trade", true);
        remember(SAM, MAPMAKER, "personal", false);

        LanguageModelRequest request = say(SAM, "Any news?");

        assertFalse(everythingSent(request).contains("wool is dear"));
        assertFalse(everythingSent(request).contains("old oak"));
        assertTrue(everythingSent(request).contains("mapmaker from Larkspur"), "its memory of the player is untouched");
    }

    @Test
    void thePlayerWhoToldItHearsTheirOwnConfidenceAgainFromAnyResident() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        remember(ANA, WOOL, "trade", false);
        remember(ANA, HOARD, "trade", true);
        remember(SAM, MAPMAKER, "personal", false);

        LanguageModelRequest request = say(ANA, "Do you remember what I told you?");

        JsonArray remembered = JsonParser.parseString(request.context()).getAsJsonObject()
                .getAsJsonArray("mention_only_if_it_comes_up_you_remember");
        assertEquals(List.of(WOOL, HOARD), List.of(remembered.get(0).getAsString(), remembered.get(1).getAsString()));
        assertFalse(everythingSent(request).contains("mapmaker"), "and nothing of Sam's, from one that never gossips");
    }

    @Test
    void storageIsAskedForCandidatesAndTheMemoryRequestIsToldWhatIsAlreadyKnownOfThePlayer() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH, true);
        remember(ANA, WOOL, "trade", false);
        remember(SAM, MAPMAKER, "personal", false);

        say(SAM, "Hello again.");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Hello, Sam."));
        drain();
        service.end(SAM);

        verify(minds).recall(any(), eq(TurnMemories.CANDIDATES), argThat(asked -> asked.contains(SAM)
                && asked.contains(NameKey.id("hello").orElseThrow()) && asked.size() == 3));
        verify(writer).remember(any(), any(), argThat(known -> known.remembered().equals(List.of(MAPMAKER))
                        && known.opinion().equals(Optional.empty())));
    }

    @Test
    void whatTheResidentThinksOfThePlayerReachesTheirRequestAndTheMemoryRequestThatMayReviseIt() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        remember(SAM, "Sam is open-handed and I think well of him.", ConversationRecollection.OPINION, false);
        remember(SAM, MAPMAKER, "personal", false);
        remember(ANA, "Ana drives a hard bargain and I do not trust her.", ConversationRecollection.OPINION, false);

        LanguageModelRequest request = say(SAM, "Hello again.");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Hello, Sam."));
        drain();
        service.end(SAM);

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertTrue(context.get("you_have_talked_with_them_before").getAsBoolean());
        assertEquals("Sam is open-handed and I think well of him.", context.get("what_you_think_of_them").getAsString());
        assertFalse(everythingSent(request).contains("hard bargain"), "one that never gossips keeps its view of Ana");
        verify(writer).remember(any(), any(), argThat(known -> known.remembered().equals(List.of(MAPMAKER))
                        && known.opinion().equals(Optional.of("Sam is open-handed and I think well of him."))));
    }

    @Test
    void theNameAPlayerGaveReachesTheirRequestAndTheMemoryRequestAndTheAccountNameReachesNeither() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        remember(SAM, "Garrick", ConversationRecollection.NAME, false);
        remember(SAM, "Garrick told me he is a mapmaker from Larkspur.", "personal", false);
        remember(ANA, "Ana", ConversationRecollection.NAME, false);

        LanguageModelRequest request = say(SAM, "Hello again.");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Hello, Garrick."));
        drain();
        service.end(SAM);

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals("Garrick", context.getAsJsonObject("speaking_with").get("the_name_they_gave_you").getAsString());
        assertEquals(1, context.getAsJsonArray("mention_only_if_it_comes_up_you_remember").size(),
                "the name is known, not recited as a memory");
        assertFalse(everythingSent(request).contains("Sam"), "\"Sam\" is this player's account name");
        verify(writer).remember(any(), any(), argThat(known -> known.remembered().equals(List.of("Garrick told me he is a mapmaker from Larkspur."))
                        && known.opinion().equals(Optional.empty())
                        && known.name().equals(Optional.of("Garrick"))));
    }

    @Test
    void whatWasSaidOfAPlayerByTheirNameReachesTheirRequestAndTheMemoryRequestThatMayAnswerIt() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        UUID garrick = ai.epic.minds.memory.NameKey.id("Garrick").orElseThrow();
        UUID hilda = ai.epic.minds.memory.NameKey.id("Hilda").orElseThrow();
        remember(garrick, "Ana says Garrick stole from the storehouse, and I half believe it.",
                ConversationRecollection.REPUTE, false);
        remember(hilda, "Hilda is said to be a fine baker.", ConversationRecollection.REPUTE, false);
        remember(SAM, "Garrick", ConversationRecollection.NAME, false);

        LanguageModelRequest request = say(SAM, "Good morning.");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Is it."));
        drain();
        service.end(SAM);

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals("Ana says Garrick stole from the storehouse, and I half believe it.",
                context.get("what_you_have_heard_others_say_of_them").getAsString());
        assertFalse(everythingSent(request).contains("fine baker"), "one that never gossips keeps what it heard of Hilda");
        verify(writer).remember(any(), any(), argThat(known -> known.saidOfThem().equals(
                Optional.of("Ana says Garrick stole from the storehouse, and I half believe it."))
                && known.thoughtOfNamed().equals(java.util.Map.of(garrick,
                        "Ana says Garrick stole from the storehouse, and I half believe it.", hilda,
                        "Hilda is said to be a fine baker."))));
    }

    @Test
    void whatIsPassedOnIsReportedOnceForAConversationAndAgainOnlyWhenItChanges() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH, true);
        remember(ANA, WOOL, "trade", false);

        say(SAM, "Any news?");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "Wool is dear, they say."));
        drain();
        say(SAM, "Is that so?");
        generations.getLast().complete(LanguageModelResult.completed(requests.getLast(), "So Ana says."));
        drain();
        assertEquals(1, log.size());

        remember(ANA, "Ana told me she saw a creeper by the well.", "danger", false);
        say(SAM, "Anything else?");

        assertEquals(2, log.size());
        assertTrue(log.getLast().startsWith("Resident gossip: passed=2 in_confidence=0 withheld=0 for_pay=0 bought=0 silent=0 "));
    }

    @Test
    void aResidentThatKnowsNothingOfAnyoneElseLeavesNoGossipLine() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH, true);
        remember(SAM, MAPMAKER, "personal", false);

        say(SAM, "Hello.");

        assertTrue(log.isEmpty());
    }

    @Test
    void anotherPlayersBlowLeavesTheResidentShakenWithoutTellingWhoStruckIt() {
        resident(nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW, true);
        Instant struck = NOON.minusSeconds(300);
        recalled.add(new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.OBSERVED_EVENT, struck), "A player attacked me.", struck, Optional.of(ANA),
                Optional.of("danger"), false, java.util.Optional.empty()));

        LanguageModelRequest request = say(SAM, "Hello.");

        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals("still shaken from being hurt not long ago", context.get("your_mood_just_now").getAsString(),
                "five minutes after the blow, by the conversation's clock");
        assertFalse(everythingSent(request).contains("attacked"), "what befell it, never who did it");
    }

    /** Takes the first character whose drawn nature fits and builds the service around it. */
    private void resident(Predicate<PersonaTraits> nature, boolean gossipSwitch) {
        character = null;
        for (long index = 1; index < 100_000 && character == null; index++) {
            UUID candidate = new UUID(77, index);
            if (nature.test(PersonaTraits.of(candidate))) {
                character = candidate;
            }
        }
        VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male", "home",
                "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(call.getArgument(0), character)));
        when(minds.captureResident(any())).thenReturn(ApiResult.success(resident));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.<Binding>getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.<Binding>getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenAnswer(call -> CompletableFuture.completedFuture(List.copyOf(recalled)));
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            requests.add(PlayerDialogueGrounding.ground(call.getArgument(1), resident));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        PlayerDialoguePort port = new PlayerDialoguePort() {
            @Override
            public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
                return ApiResult.success(new DialogueTarget(actor, character, entity, playerId,
                        playerId.equals(SAM) ? "Sam" : "Ana", "Bob"));
            }

            @Override
            public boolean publish(DialogueTarget expected, String text) {
                return true;
            }

            @Override
            public Presence presence(DialogueTarget target) {
                return Presence.PRESENT;
            }

            @Override
            public void notice(UUID playerId, String text) {
            }
        };
        service = new PlayerDialogueService(minds, port, callbacks::add, () -> true, Clock.fixed(NOON, ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6), writer,
                new ConversationHolds(Optional::empty, () -> true, callbacks::add, line -> { }),
                ConversationActions.none(),
                new TurnKnowledge(VillageKnowledge.none(), CharacterSheets.none(), gossipSwitch, line -> {
                    if (line.startsWith("Resident gossip:")) {
                        log.add(line); // The menu line is another owner's report.
                    }
                }), line -> { });
    }

    /** Adds a memory of a conversation with this player; recall returns them in the order added. */
    private void remember(UUID player, String text, String topic, boolean confidential) {
        recalled.add(new ActorMemoryEntry(actor, character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(player),
                Optional.of(topic), confidential, java.util.Optional.empty()));
    }

    /** Has this player say one line and returns the request the resident's reply was asked with. */
    private LanguageModelRequest say(UUID player, String line) {
        int before = requests.size();
        service.say(player, entity, line);
        drain();
        assertEquals(before + 1, requests.size(), "the line reached generation");
        return requests.getLast();
    }

    private void drain() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

    private static String everythingSent(LanguageModelRequest request) {
        StringBuilder sent = new StringBuilder(request.instruction()).append(request.context()).append(request.input());
        request.history().forEach(turn -> sent.append(turn.content()));
        return sent.toString();
    }
}
