package ai.epic.minds.runtime.village;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.memory.ResidentExchange;
import ai.epic.minds.runtime.dialogue.PersonaTraits;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.dialogue.ResidentSpeechPort;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Cause;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Encounter;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link VillageTalk}: which encounters between residents are put into words,
 * how the lines reach the players within hearing, what each resident stores, what each body's
 * state adds, that a trade is told from the bargain its encounter carries, that a secret one lets
 * slip is stored by the other as a secret and is not said back where a player can hear, the
 * operator lines a talk and a silence leave, and every bound on a talk nobody asked for. The encounter port, the audience, the mind service and the clock are
 * fakes the test drives by hand, and continuations are a queue it drains, so no Villagers, Paper,
 * model or database takes part and nothing here shows what a model writes.
 */
final class VillageTalkTest {
    private static final UUID PLAYER = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID SAM = UUID.fromString("00000000-0000-4000-8000-000000000007");

    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicLong millis = new AtomicLong(1_000_000_000L);
    private final ArrayDeque<Runnable> posted = new ArrayDeque<>();
    private final List<String> log = new ArrayList<>();
    private final FakeEncounters encounters = new FakeEncounters();
    private final FakeAudience audience = new FakeAudience();
    private final FakeMind mind = new FakeMind();
    private final Map<UUID, VillagerMindContext> residents = new HashMap<>();
    private final Set<UUID> inPlayerTalk = new HashSet<>();
    private final Map<UUID, JsonObject> music = new HashMap<>();
    private final VillagerMindContext greta = villager("Greta", nature -> nature.level(Trait.GOSSIP) == Level.VERY_HIGH
            && nature.level(Trait.DISCRETION) == Level.VERY_LOW);
    private final VillagerMindContext tom = villager("Tom", nature -> nature.level(Trait.GOSSIP) == Level.VERY_LOW);
    private final VillagerMindContext ada = villager("Ada", nature -> nature.level(Trait.GOSSIP) == Level.MIDDLE);
    private final FakeSpeech speech = new FakeSpeech();
    private boolean present = true;
    private boolean overhead = true;
    private VillageTalk talk = talk(new VillageTalkSettings(true, 20, 30), true);

    @Test
    void playerJoinTakesOverOnlyTheOriginalVoicedMeetingAndOnlyItsDisplayedWords() {
        Encounter original = meet(greta, tom, Cause.AT_FEATURE);
        audience.near.put(greta.actorId(), List.of(PLAYER));
        talk.sweep();
        drain();
        assertTrue(talk.joinable(tom.actorId(), tom.characterId()).isEmpty());
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "The bridge is old.", "Keep this out."));
        assertTrue(talk.joinable(greta.actorId(), tom.characterId()).isEmpty());
        var eligible = talk.joinable(tom.actorId(), tom.characterId()).orElseThrow();
        assertEquals(original, eligible.encounter());
        assertEquals(Map.of(PLAYER, "Greta: The bridge is old."), eligible.heard());
        talk.joined(UUID.randomUUID());
        assertTrue(talk.joinable(tom.actorId(), tom.characterId()).isPresent());
        talk.joined(original.id());
        assertTrue(talk.joinable(tom.actorId(), tom.characterId()).isEmpty());
        talk.sweep(); talk.sweep();
        assertEquals(1, speech.shown.size());
        assertTrue(mind.stored.isEmpty());
        assertEquals(1, mind.requests.size());
    }

    @Test
    void listenersWhoArriveAfterTheRequestNeverReceiveItsChatOrOverheadLines() {
        meet(greta, tom, Cause.PASSING);
        audience.near.put(greta.actorId(), List.of(PLAYER));
        talk.sweep(); drain();
        UUID late = UUID.randomUUID();
        audience.near.put(greta.actorId(), List.of(PLAYER, late));
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Good morning."));
        assertEquals(List.of(PLAYER + " <- Greta to Tom: Morning."), audience.told);
        assertTrue(speech.shown.stream().noneMatch(line -> line.contains(late.toString())));
        audience.near.put(greta.actorId(), List.of(late));
        talk.sweep(); talk.sweep();
        assertEquals(1, audience.told.size(), "An original listener who left is not replaced by a late listener");
        assertEquals(1, mind.requests.size());
    }

    @Test
    void completedSpeechDrainsAcceptedCaptionsButPartingAbortsTheirSource() {
        var transcript = new ArrayList<ai.epic.minds.runtime.review.ConversationEntry>();
        talk.recordConversations(transcript::add);
        meet(greta, tom, Cause.PASSING); audience.near.put(greta.actorId(), List.of(PLAYER));
        talk.sweep(); drain();
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Good morning."));
        assertTrue(audience.ended.isEmpty());
        talk.sweep(); talk.sweep();
        assertEquals(List.of(greta.actorId() + ":true", tom.actorId() + ":true"), audience.ended);
        assertEquals(2, audience.told.size(), "The final line is accepted before natural source retirement");
        assertEquals(List.of("Morning.", "Good morning."), transcript.stream().map(row -> row.text()).toList());
        assertEquals(greta.characterId(), transcript.getFirst().character());
        assertEquals(tom.characterId(), transcript.getLast().character());
        assertEquals(transcript.getFirst().conversation(), transcript.getLast().conversation());
        assertEquals(mind.requests.getFirst().requestId(), transcript.getLast().turn());
        talk.close();
        assertEquals(2, audience.ended.size());
    }

    @Test
    void closingAnActiveProducerAbortsBothExactCaptionSourcesWithoutAnotherRequest() {
        meet(greta, tom, Cause.PASSING); audience.near.put(greta.actorId(), List.of(PLAYER));
        talk.sweep(); drain();
        answer(exchange(new ConversationRecollection(List.of(new ConversationMemory("Tom warned me about the gate.", "building", false)), ""),
                ConversationRecollection.NOTHING, "Morning.", "Watch the gate."));
        talk.close();
        assertTrue(mind.stored.isEmpty(), "a producer shutdown cannot commit something Tom never said");
        assertEquals(List.of(greta.actorId() + ":false", tom.actorId() + ":false"), audience.ended);
        assertEquals(1, mind.requests.size());
        talk.sweep(); assertEquals(1, audience.told.size());
    }

    @Test
    void audibleMusicUsesTheExistingSingleEncounterRequestWithoutNewListenersOrRequests() {
        meet(greta, tom, Cause.AT_FEATURE);
        audience.near.put(greta.actorId(), List.of(PLAYER));
        JsonObject heard = new JsonObject();
        heard.addProperty("song", "A Song");
        music.put(greta.actorId(), heard);
        talk.sweep();
        heard.addProperty("song", "Changed later");
        drain();
        assertEquals(1, mind.requests.size());
        var input = JsonParser.parseString(mind.requests.getFirst().input()).getAsJsonObject();
        assertEquals("A Song", input.getAsJsonObject("first")
                .getAsJsonObject("music_you_can_hear_and_may_remark_on").get("song").getAsString());
        assertFalse(input.getAsJsonObject("second").has("music_you_can_hear_and_may_remark_on"));
        assertEquals(List.of(greta.characterId(), tom.characterId()), mind.recalls);
        assertTrue(mind.stored.isEmpty(), "merely building a prompt invents no music memory");
    }

    @Test
    void anEncounterIsVoicedLineByLineToThoseWithinHearingAndBothRememberIt() {
        Encounter meeting = meet(greta, tom, Cause.AT_FEATURE);
        audience.near.put(greta.actorId(), List.of(PLAYER));

        talk.sweep();
        drain();

        assertEquals(Map.of(meeting.id(), VillageTalk.EXTEND_TICKS), encounters.extended);
        assertEquals(Map.of(greta.characterId(), Set.of(tom.characterId(), NameKey.id("Tom").orElseThrow()),
                        tom.characterId(), Set.of(greta.characterId(), NameKey.id("Greta").orElseThrow())), mind.askedAfter,
                "each is read what it keeps of the other, and what it was told of whoever goes by the other's name");
        assertEquals(1, mind.requests.size());
        assertEquals(LanguageModelRequest.Intent.RESIDENT_EXCHANGE, mind.requests.getFirst().intent());
        assertEquals(greta.actorId(), mind.requests.getFirst().actorId(), "charged to the first resident");
        assertTrue(mind.requests.getFirst().instruction().contains("who meet where the village gathers"));
        assertTrue(audience.told.isEmpty(), "nothing is said before it is written");

        answer(exchange(new ConversationRecollection(List.of(new ConversationMemory("Tom told me the gate sticks.",
                        "building", false)), "Tom is steady and I like him."),
                new ConversationRecollection(List.of(), "Greta cannot hold her tongue."),
                "Morning, Tom.", "Morning. The gate sticks again.", "I'll tell the carpenter."));

        assertEquals(List.of(PLAYER + " <- Greta to Tom: Morning, Tom."), audience.told, "the first line at once");
        assertEquals(List.of(greta.actorId() + " says for " + VillageTalk.OVERHEAD_TICKS + " to [" + PLAYER
                + "]: Morning, Tom."), speech.shown, "and over her head, for the same listener");
        assertTrue(mind.stored.isEmpty(), "a written response is not yet a heard observation");
        talk.sweep();
        assertEquals(1, audience.told.size(), "a line every two seconds");
        talk.sweep();
        assertEquals(PLAYER + " <- Tom to Greta: Morning. The gate sticks again.", audience.told.get(1));
        assertTrue(mind.stored.isEmpty(), "the third line is still outstanding");
        talk.sweep();
        talk.sweep();
        assertEquals(List.of(
                new Stored(greta.actorId(), greta.characterId(), "Tom told me the gate sticks.", tom.characterId(), "building",
                        false),
                new Stored(greta.actorId(), greta.characterId(), "Tom is steady and I like him.", tom.characterId(),
                        ConversationRecollection.OPINION, false),
                new Stored(tom.actorId(), tom.characterId(), "Greta cannot hold her tongue.", greta.characterId(),
                        ConversationRecollection.OPINION, false)), mind.stored);
        assertEquals(2, new HashSet<>(mind.sources).size() - 1, "each stored memory has a source of its own");

        assertEquals("Village talk memory: outcome=kept count=3 views=0 code=stored first=" + greta.actorId() + " second="
                + tom.actorId(), log.getFirst());

        assertEquals(PLAYER + " <- Greta to Tom: I'll tell the carpenter.", audience.told.get(2));
        assertEquals("Village talk: outcome=spoken code=said lines=3 listeners=1 first=" + greta.actorId()
                + " second=" + tom.actorId(), log.getLast());
        assertEquals(2, log.size());
        talk.sweep();
        assertEquals(3, audience.told.size());
        assertEquals(3, speech.shown.size());
        assertTrue(speech.shown.get(1).startsWith(tom.actorId() + " says"), "each line over its own speaker");
        assertEquals(1, mind.requests.size(), "an encounter is considered once");
    }

    @Test
    void withoutASpeechPortATalkShowsInChatAlone() {
        overhead = false;
        audience.near.put(greta.actorId(), List.of(PLAYER));
        meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Morning."));

        assertEquals(1, audience.told.size());
        assertTrue(speech.shown.isEmpty());
    }

    @Test
    void nothingIsAskedWithoutAListenerWhileSwitchedOffOffThreadOrWithoutVillagersEncounters() {
        meet(greta, tom, Cause.PASSING);

        talk.sweep();
        assertTrue(mind.requests.isEmpty() && encounters.extended.isEmpty(), "nobody is there to hear it");
        assertTrue(log.isEmpty(), "and an encounter nobody could hear leaves no line");

        audience.near.put(tom.actorId(), List.of(PLAYER));
        meet(greta, ada, Cause.PASSING);
        audience.near.put(ada.actorId(), List.of(PLAYER));
        VillageTalk off = talk(new VillageTalkSettings(false, 20, 30), true);
        off.sweep();
        main.set(false);
        talk.sweep();
        main.set(true);
        present = false;
        talk.sweep();
        drain();

        assertTrue(mind.requests.isEmpty() && mind.recalls.isEmpty() && encounters.extended.isEmpty());
        present = true;
        talk.sweep();
        drain();
        assertEquals(1, mind.requests.size(), "the second encounter, which someone can hear");
    }

    @Test
    void theSameTwoRestBetweenTalksAndTheServerHasAnHourlyLimit() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        audience.near.put(ada.actorId(), List.of(PLAYER));
        talk = talk(new VillageTalkSettings(true, 2, 30), true);
        speakOnce(meet(greta, tom, Cause.PASSING));

        speakOnce(meet(tom, greta, Cause.PASSING));
        assertEquals(1, mind.requests.size(), "the same two, whichever is named first, are resting");
        assertEquals("Village talk: outcome=silent code=resting lines=0 listeners=0 first=" + tom.actorId() + " second="
                + greta.actorId(), log.getLast(), "and the operator is told what kept them silent");

        millis.addAndGet(30 * 60_000L);
        speakOnce(meet(greta, tom, Cause.PASSING));
        assertEquals(2, mind.requests.size());

        speakOnce(meet(ada, tom, Cause.PASSING));
        assertEquals(2, mind.requests.size(), "two talks have been started this hour");
        assertTrue(log.getLast().startsWith("Village talk: outcome=silent code=hourly_limit "));
        millis.addAndGet(30 * 60_000L);
        speakOnce(meet(ada, tom, Cause.PASSING));
        assertEquals(3, mind.requests.size(), "the first of them is now an hour old");
    }

    @Test
    void aResidentInAPlayersTalkOverItsSpendCapOrNoLongerItselfIsLeftAlone() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        inPlayerTalk.add(tom.actorId());
        meet(greta, tom, Cause.PASSING);
        talk.sweep();
        inPlayerTalk.clear();

        mind.refusal = Optional.of("spend_actor_day");
        meet(greta, ada, Cause.PASSING);
        talk.sweep();
        mind.refusal = Optional.empty();

        Encounter stale = new Encounter(UUID.randomUUID(), greta.actorId(), UUID.randomUUID(), tom.actorId(),
                tom.characterId(), Cause.PASSING, 100);
        encounters.current.add(stale);
        talk.sweep();

        encounters.refuseExtend = true;
        meet(tom, ada, Cause.PASSING);
        audience.near.put(tom.actorId(), List.of(PLAYER));
        talk.sweep();
        drain();

        assertTrue(mind.requests.isEmpty() && mind.recalls.isEmpty());
        assertEquals(List.of("in_player_talk", "spend_actor_day", "resident_unknown", "not_extended"),
                log.stream().map(line -> line.substring("Village talk: outcome=silent code=".length(),
                        line.indexOf(" lines="))).toList(), "each left alone, and each for its own reason");
    }

    @Test
    void anEncounterThatEndedBeforeTheReplyIsDroppedAndOneThatEndsMidTalkStopsThere() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        Encounter first = meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();
        encounters.current.remove(first);

        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Morning."));

        assertTrue(audience.told.isEmpty() && mind.stored.isEmpty(), "they parted before a word was ready");
        assertEquals("Village talk: outcome=dropped code=encounter_ended lines=0 listeners=0 first=" + greta.actorId()
                + " second=" + tom.actorId(), log.getLast());

        millis.addAndGet(31 * 60_000L);
        Encounter second = meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();
        var laterHearsay = new ConversationRecollection(List.of(), "", "", List.of(
                new ConversationRecollection.View("Oswin", "Greta said Oswin stole bread.")));
        answer(exchange(new ConversationRecollection(List.of(), "Tom is steady."), laterHearsay,
                "Morning.", "Morning.", "I heard Oswin stole bread."));
        encounters.current.remove(second);
        talk.sweep();

        assertEquals(1, audience.told.size());
        assertFalse(mind.stored.stream().anyMatch(fact -> fact.topic().equals(ConversationRecollection.REPUTE)
                && fact.counterpart().equals(NameKey.id("Oswin").orElseThrow())),
                "Tom never heard Greta's third line about Oswin: " + mind.stored);
        assertTrue(mind.stored.isEmpty(), "a whole-conversation opinion also needs the full encounter");
        assertEquals("Village talk: outcome=parted code=encounter_ended lines=1 listeners=1 first=" + greta.actorId()
                + " second=" + tom.actorId(), log.getLast());
    }

    @Test
    void aFailedRequestAReplyThatIsNoExchangeAndASoftwareLineShowAndStoreNothing() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        audience.near.put(ada.actorId(), List.of(PLAYER));
        meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();
        mind.answers.getLast().complete(LanguageModelResult.unavailable(mind.requests.getLast(), "model_busy"));
        drain();

        meet(greta, ada, Cause.PASSING);
        talk.sweep();
        drain();
        mind.answers.getLast().complete(LanguageModelResult.completed(mind.requests.getLast(), "Morning, Ada."));
        drain();

        meet(ada, tom, Cause.PASSING);
        talk.sweep();
        drain();
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.",
                "As an AI language model, I cannot chat."));

        assertTrue(audience.told.isEmpty() && mind.stored.isEmpty());
        assertEquals(List.of("failed code=model_busy", "failed code=exchange_refused", "failed code=exchange_refused"),
                log.stream().map(line -> line.substring("Village talk: outcome=".length(), line.indexOf(" lines="))).toList());
    }

    @Test
    void whatOneSaysOfSomebodyLeavesTheOtherAViewKeptUnderThatNameAndNoneWithSharingOff() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        ConversationRecollection toms = new ConversationRecollection(List.of(), "", "", List.of(
                new ConversationRecollection.View("Oswin", "Greta says Oswin stole from the storehouse, and I half believe it."),
                new ConversationRecollection.View("Greta", "Greta talks too much.")));
        ResidentExchange exchange = exchange(ConversationRecollection.NOTHING, toms,
                "Tom, that Oswin stole from the storehouse.", "Did he now.");

        meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();
        answer(exchange);
        assertTrue(mind.stored.isEmpty());
        talk.sweep(); talk.sweep();

        assertEquals(1, mind.stored.size());
        assertEquals(tom.characterId(), mind.stored.getFirst().characterId());
        assertEquals("Greta says Oswin stole from the storehouse, and I half believe it.", mind.stored.getFirst().text());
        assertEquals(ConversationRecollection.REPUTE, mind.stored.getFirst().topic());
        assertEquals(ai.epic.minds.memory.NameKey.id("Oswin").orElseThrow(), mind.stored.getFirst().counterpart());
        assertEquals("Village talk memory: outcome=kept count=1 views=1 code=stored first=" + greta.actorId() + " second="
                + tom.actorId(), log.getFirst());

        talk.close();
        mind.stored.clear();
        talk = talk(new VillageTalkSettings(true, 20, 30), false);
        audience.near.put(ada.actorId(), List.of(PLAYER));
        meet(ada, tom, Cause.PASSING);
        talk.sweep();
        drain();
        answer(exchange);
        talk.sweep(); talk.sweep();
        assertTrue(mind.stored.isEmpty(), "with sharing switched off, talk shapes no view");
    }

    @Test
    void aTalkThatLeavesNothingToKeepSaysSoAndAWriteTheStoreRefusesIsReported() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        audience.near.put(ada.actorId(), List.of(PLAYER));
        speakOnce(meet(greta, tom, Cause.PASSING));
        assertEquals("Village talk memory: outcome=nothing count=0 views=0 code=nothing_worth_keeping first=" + greta.actorId()
                + " second=" + tom.actorId(), log.getFirst());

        mind.refuseWrites = true;
        meet(ada, tom, Cause.PASSING);
        talk.sweep();
        drain();
        answer(exchange(new ConversationRecollection(List.of(new ConversationMemory("Tom told me the gate sticks.",
                "building", false)), "Tom is steady."), ConversationRecollection.NOTHING, "Morning.", "Morning."));

        talk.sweep(); talk.sweep();
        assertEquals(1, audience.told.stream().filter(line -> line.contains("Ada to Tom")).count(), "what was said stands");
        assertTrue(log.contains("Village talk memory: outcome=failed count=0 views=0 code=write_failed first=" + ada.actorId() + " second="
                + tom.actorId()));
    }

    @Test
    void eachSpeaksOnlyFromWhatItsNatureLetsItTellAndAnUnchangedViewIsNotStoredAgain() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        mind.memories.put(greta.characterId(), List.of(
                memory(greta, SAM, "Sam told me in confidence where his hoard is.", "personal", true),
                memory(greta, tom.characterId(), "Tom is steady.", ConversationRecollection.OPINION, false)));
        mind.memories.put(tom.characterId(), List.of(
                memory(tom, SAM, "Sam told me in confidence that he is leaving.", "personal", true)));
        meet(greta, tom, Cause.PASSING);

        talk.sweep();
        drain();

        String input = mind.requests.getFirst().input();
        assertTrue(input.contains("where his hoard is"), "she cannot keep a secret, and it is hers to let slip");
        assertTrue(input.contains("\"thinks_of_the_other\":\"Tom is steady.\""));
        assertFalse(input.contains("he is leaving"), "he never talks of people: his prompt holds nothing of Sam");
        assertEquals(List.of(greta.characterId(), tom.characterId()), mind.recalls);

        answer(exchange(new ConversationRecollection(List.of(), "Tom is steady."),
                new ConversationRecollection(List.of(), ""), "Morning.", "Morning."));
        talk.sweep(); talk.sweep();
        assertTrue(mind.stored.isEmpty(), "the view she already held is not stored again");

        VillageTalk silent = talk(new VillageTalkSettings(true, 20, 30), false);
        meet(greta, ada, Cause.PASSING);
        silent.sweep();
        drain();
        assertFalse(mind.requests.getLast().input().contains("where his hoard is"),
                "with sharing switched off nobody passes anything on, to a resident either");
    }

    @Test
    void aSecretLetSlipIsStoredAsASecretAndIsNotSaidBackWhereAPlayerCanHear() {
        VillagerMindContext bram = villager("Bram", nature -> nature.level(Trait.DISCRETION) == Level.VERY_HIGH);
        String secret = "Greta told me Sam hides his emeralds under the old oak by the well.";
        audience.near.put(greta.actorId(), List.of(PLAYER));
        mind.memories.put(greta.characterId(), List.of(memory(greta, SAM,
                "Sam told me in confidence that he hides his emeralds under the old oak by the well.", "personal", true)));
        Encounter first = meet(greta, bram, Cause.PASSING);
        talk.sweep();
        drain();

        answer(exchange(
                new ConversationRecollection(List.of(new ConversationMemory(
                        "I told Bram that Sam hides his emeralds under the old oak.", "people", false)), ""),
                new ConversationRecollection(List.of(new ConversationMemory(secret, "people", false)), ""),
                "Bram, Sam hides his emeralds under the old oak by the well.", "You should not tell me that."));

        assertTrue(mind.stored.isEmpty());
        talk.sweep(); talk.sweep();
        assertEquals(List.of(new Stored(bram.actorId(), bram.characterId(), secret, greta.characterId(), "people", true)),
                mind.stored, "her own telling is not stored again, and what he heard keeps its mark whatever the reply said");

        // The next time the two stop together a player can hear them, as at every voiced talk.
        encounters.current.remove(first);
        mind.memories.put(bram.characterId(), List.of(memory(bram, greta.characterId(), secret, "people", true)));
        millis.addAndGet(31 * 60_000L);
        meet(bram, greta, Cause.PASSING);
        talk.sweep();
        drain();

        JsonObject input = JsonParser.parseString(mind.requests.getLast().input()).getAsJsonObject();
        assertFalse(input.getAsJsonObject("first").toString().contains("old oak"),
                "one who keeps secrets does not say hers back to her where somebody else can hear");
        assertTrue(input.getAsJsonObject("second").toString().contains("old oak"), "she still lets it slip herself");
    }

    @Test
    void eachBodysStateGivesItsMoodAndTheHourAndABodyThatCannotBeReadCostsOnlyThat() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        audience.near.put(ada.actorId(), List.of(PLAYER));
        mind.senses.put(greta.actorId(), JsonParser.parseString("""
                {"hunger":{"food_level":3,"max_food_level":20},"environment":{"unknown":"environment_unavailable"}}
                """).getAsJsonObject());
        mind.senses.put(tom.actorId(), JsonParser.parseString("""
                {"environment":{"time_of_day":"morning","weather":"rain","rain_falling_on_me":false,"open_sky_above":false}}
                """).getAsJsonObject());
        meet(greta, tom, Cause.PASSING);
        talk.sweep();
        drain();

        String input = mind.requests.getFirst().input();
        assertTrue(input.startsWith("{\"now\":{\"time_of_day\":\"morning\",\"weather\":\"rain\"},\"first\":"),
                "her body could not read the sky, so his gives the hour and the weather: " + input);
        assertTrue(input.contains("\"mood\":\"hungry and short-tempered for it\"},\"second\":"), "the hunger is hers");
        assertFalse(input.substring(input.indexOf("\"second\":")).contains("\"mood\""), "an ordinary moment has no mood");
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Morning."));
        talk.sweep();
        talk.sweep();
        encounters.current.clear();

        mind.sensesFail = true;
        meet(ada, tom, Cause.PASSING);
        talk.sweep();
        drain();

        assertEquals(2, mind.requests.size(), "a body that cannot be read does not stop the talk");
        assertFalse(mind.requests.getLast().input().contains("\"now\"") || mind.requests.getLast().input().contains("\"mood\""));
    }

    @Test
    void onlyOneTalkIsInTheMakingAtATimeAndClosingAbandonsIt() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        audience.near.put(ada.actorId(), List.of(PLAYER));
        meet(greta, tom, Cause.PASSING);
        Encounter waiting = meet(ada, tom, Cause.PASSING);

        talk.sweep();
        drain();
        talk.sweep();
        drain();
        assertEquals(1, mind.requests.size());
        assertFalse(encounters.extended.containsKey(waiting.id()), "the second waits its turn, unextended");

        talk.close();
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Morning."));
        talk.sweep();
        drain();

        assertTrue(audience.told.isEmpty() && mind.stored.isEmpty());
        assertEquals(1, mind.requests.size());
    }

    @Test
    void aTradeIsVoicedFromTheBargainItsEncounterCarries() {
        audience.near.put(greta.actorId(), List.of(PLAYER));
        Encounter trade = new Encounter(UUID.randomUUID(), greta.actorId(), greta.characterId(), tom.actorId(),
                tom.characterId(), Cause.TRADE, 100, Optional.of(new ResidentEncounterPort.Deal(tom.characterId(),
                greta.characterId(), new ResidentEncounterPort.Goods("oak log", 2),
                Optional.of(new ResidentEncounterPort.Goods("carrot", 4)), true, false, 3, 5, 2)));
        encounters.current.add(trade);

        talk.sweep();
        drain();

        assertEquals(1, mind.requests.size(), "a trade is an encounter like another, under the same bounds");
        LanguageModelRequest request = mind.requests.getFirst();
        assertTrue(request.instruction().contains("as they meet to trade"));
        JsonObject bargain = JsonParser.parseString(request.input()).getAsJsonObject().getAsJsonObject("bargain");
        assertEquals("Tom", bargain.get("buyer").getAsString(), "the second of the two came to buy");
        assertEquals("Greta", bargain.get("seller").getAsString());
        assertEquals(4, bargain.get("price_paid").getAsInt());
        assertEquals("a little back and forth", bargain.get("bargaining").getAsString());

        assertThrows(IllegalArgumentException.class, () -> new Encounter(UUID.randomUUID(), greta.actorId(),
                greta.characterId(), tom.actorId(), tom.characterId(), Cause.TRADE, 100), "a trade without its bargain");
        assertThrows(IllegalArgumentException.class, () -> new Encounter(UUID.randomUUID(), greta.actorId(),
                greta.characterId(), tom.actorId(), tom.characterId(), Cause.PASSING, 100, trade.deal()),
                "a bargain on a meeting that is no trade");
        assertThrows(IllegalArgumentException.class, () -> new Encounter(UUID.randomUUID(), greta.actorId(),
                greta.characterId(), ada.actorId(), ada.characterId(), Cause.TRADE, 100, trade.deal()),
                "a bargain between two others");
        answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING,
                "My village shop sells two logs for four carrots.", "Four carrots it is."));
        talk.sweep();
        assertTrue(audience.told.isEmpty());
        assertTrue(mind.stored.isEmpty());
        assertEquals(1, mind.requests.size());
    }

    /** Runs one encounter from its start to its last line, if it is voiced at all. */
    private void speakOnce(Encounter encounter) {
        int before = mind.requests.size();
        talk.sweep();
        drain();
        if (mind.requests.size() > before) {
            answer(exchange(ConversationRecollection.NOTHING, ConversationRecollection.NOTHING, "Morning.", "Morning."));
            talk.sweep();
            talk.sweep();
        }
        encounters.current.remove(encounter);
    }

    private Encounter meet(VillagerMindContext first, VillagerMindContext second, Cause cause) {
        Encounter encounter = new Encounter(UUID.randomUUID(), first.actorId(), first.characterId(), second.actorId(),
                second.characterId(), cause, 100);
        encounters.current.add(encounter);
        return encounter;
    }

    private void answer(ResidentExchange exchange) {
        mind.answers.getLast().complete(LanguageModelResult.completed(mind.requests.getLast(), exchange.toJson()));
        drain();
    }

    /** An exchange whose lines alternate, the first resident speaking first. */
    private static ResidentExchange exchange(ConversationRecollection first, ConversationRecollection second,
                                             String... lines) {
        List<ResidentExchange.Line> spoken = new ArrayList<>();
        for (int index = 0; index < lines.length; index++) {
            spoken.add(new ResidentExchange.Line(index % 2 == 0, lines[index]));
        }
        return new ResidentExchange(spoken, first, second);
    }

    private void drain() {
        while (!posted.isEmpty()) {
            posted.removeFirst().run();
        }
    }

    private VillageTalk talk(VillageTalkSettings settings, boolean gossip) {
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis.get());
            }
        };
        return new VillageTalk(() -> present ? Optional.of(encounters) : Optional.empty(),
                () -> overhead ? Optional.of(speech) : Optional.empty(), audience,
                actor -> Optional.ofNullable(residents.get(actor)), character -> Optional.empty(), resident -> Optional.ofNullable(music.get(resident.actorId())), inPlayerTalk::contains,
                mind, posted::add, main::get, clock, settings, gossip, log::add);
    }

    /** The first character whose drawn nature fits, as a resident of this name. */
    private VillagerMindContext villager(String name, Predicate<PersonaTraits> nature) {
        UUID character = null;
        for (long index = 1; character == null; index++) {
            UUID candidate = new UUID(name.hashCode(), index);
            if (nature.test(PersonaTraits.of(candidate))) {
                character = candidate;
            }
        }
        VillagerMindContext resident = new VillagerMindContext(UUID.randomUUID(), character, name, "farmer", "female",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        residents.put(resident.actorId(), resident);
        return resident;
    }

    private static ActorMemoryEntry memory(VillagerMindContext owner, UUID counterpart, String text, String topic,
                                           boolean confidential) {
        Instant then = Instant.parse("2026-11-09T12:00:00Z");
        return new ActorMemoryEntry(owner.actorId(), owner.characterId(), new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, then), text, then, Optional.of(counterpart),
                Optional.of(topic), confidential, java.util.Optional.empty());
    }

    /** One memory as it was handed to the store. */
    private record Stored(UUID actorId, UUID characterId, String text, UUID counterpart, String topic,
                          boolean confidential) {
    }

    private static final class FakeEncounters implements ResidentEncounterPort {
        private final List<Encounter> current = new ArrayList<>();
        private final Map<UUID, Integer> extended = new HashMap<>();
        private boolean refuseExtend;

        @Override
        public List<Encounter> current() {
            return List.copyOf(current);
        }

        @Override
        public OptionalInt extend(UUID encounterId, int ticks) {
            if (refuseExtend) {
                return OptionalInt.empty();
            }
            extended.put(encounterId, ticks);
            return OptionalInt.of(ticks);
        }
    }

    private static final class FakeAudience implements VillageAudiencePort {
        private final Map<UUID, List<UUID>> near = new HashMap<>();
        private final List<String> told = new ArrayList<>();
        private final List<String> ended = new ArrayList<>();

        @Override
        public List<UUID> listeners(UUID actorId) {
            return near.getOrDefault(actorId, List.of());
        }

        @Override public void ended(UUID actorId, UUID characterId, boolean spoken) { ended.add(actorId + ":" + spoken); }

        @Override
        public void tell(UUID playerId, UUID actorId, UUID characterId, String line) {
            told.add(playerId + " <- " + line);
        }
    }

    private static final class FakeSpeech implements ResidentSpeechPort {
        private final List<String> shown = new ArrayList<>();

        @Override
        public boolean say(UUID actorId, String text, int ticks, List<UUID> hearing) {
            shown.add(actorId + " says for " + ticks + " to " + hearing + ": " + text);
            return true;
        }

        @Override
        public int maxCharacters() {
            return 128;
        }
    }

    private static final class FakeMind implements VillageTalk.Mind {
        private final Map<UUID, List<ActorMemoryEntry>> memories = new HashMap<>();
        private final List<UUID> recalls = new ArrayList<>();
        private final List<LanguageModelRequest> requests = new ArrayList<>();
        private final List<CompletableFuture<LanguageModelResult>> answers = new ArrayList<>();
        private final List<Stored> stored = new ArrayList<>();
        private final List<UUID> sources = new ArrayList<>();
        private final Map<UUID, JsonObject> senses = new HashMap<>();
        private final Map<UUID, Set<UUID>> askedAfter = new HashMap<>();
        private Optional<String> refusal = Optional.empty();
        private boolean refuseWrites;
        private boolean sensesFail;

        @Override
        public CompletableFuture<List<ActorMemoryEntry>> recallCharacter(UUID characterId, int limit, Set<UUID> with) {
            recalls.add(characterId);
            askedAfter.put(characterId, with);
            return CompletableFuture.completedFuture(memories.getOrDefault(characterId, List.of()));
        }

        @Override
        public Optional<String> spendRefusal(UUID actorId) {
            return refusal;
        }

        @Override
        public Optional<JsonObject> observedNow(UUID actorId) {
            if (sensesFail) {
                throw new IllegalStateException("Core is reloading");
            }
            return Optional.ofNullable(senses.get(actorId));
        }

        @Override
        public CompletableFuture<LanguageModelResult> generateDetached(LanguageModelRequest request) {
            requests.add(request);
            CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
            answers.add(answer);
            return answer;
        }

        @Override
        public CompletableFuture<MemoryWriteResult> rememberConversation(UUID actorId, UUID characterId,
                ActorMemorySource source, String summary, UUID counterpart, String topic, boolean confidential, java.util.Optional<java.util.Set<UUID>> foldedSources) {
            if (refuseWrites) {
                return CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT);
            }
            stored.add(new Stored(actorId, characterId, summary, counterpart, topic, confidential));
            sources.add(source.sourceId());
            return CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        }
    }
}
