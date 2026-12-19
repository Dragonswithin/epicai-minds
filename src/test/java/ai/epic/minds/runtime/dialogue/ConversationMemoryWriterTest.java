package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.MemoryWriteResult;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ConversationMemoryWriter}: one request for a stretch of conversation,
 * charged to its player; each memory stored for the character with its player, topic and
 * confidence mark under a source of its own; offers distinguished from claimed item receipts; one operator line whatever becomes of it, with
 * nothing retried; and the receipt a paid telling leaves, which asks no model. The provider and the store are futures the test completes by hand, so no model
 * or database takes part and nothing here shows what a model writes.
 */
final class ConversationMemoryWriterTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID PLAYER = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final DialogueTarget TARGET = new DialogueTarget(ACTOR, CHARACTER, UUID.randomUUID(), PLAYER,
            "Sam", "Mara");
    private static final Instant NOON = Instant.parse("2026-11-10T12:00:00Z");
    private static final String IDS = " character=" + CHARACTER + " actor=" + ACTOR + " player=" + PLAYER;

    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<Optional<UUID>> chargedTo = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> answers = new ArrayList<>();
    private final List<Stored> stored = new ArrayList<>();
    private final List<Optional<java.util.Set<UUID>>> storedCoverage = new ArrayList<>();
    private final ArrayDeque<CompletableFuture<MemoryWriteResult>> writes = new ArrayDeque<>();
    private final List<String> lines = new ArrayList<>();
    private final ConversationMemoryWriter writer = new ConversationMemoryWriter((request, player) -> {
        requests.add(request);
        chargedTo.add(player);
        CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
        answers.add(answer);
        return answer;
    }, (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> {
        storedCoverage.add(foldedSources);
        stored.add(new Stored(actorId, characterId, source, summary, counterpart, topic, confidential));
        return writes.isEmpty() ? CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED) : writes.removeFirst();
    }, lines::add, true, java.util.Set.of("bread", "iron hoe"));

    /** One memory as it was handed to the store. */
    private record Stored(UUID actorId, UUID characterId, ActorMemorySource source, String summary, UUID counterpart,
                          String topic, boolean confidential) {
    }

    @Test
    void aStretchIsRememberedByOneRequestChargedToItsPlayerAndEachMemoryIsStoredWithItsMarks() {
        List<PublishedDialogue> turns = List.of(turn(1, "I am a mapmaker from Larkspur.", "A long road."),
                turn(2, "Tell no one: I lost my horse Juniper.", "Not a word."));

        CompletableFuture<Void> done = writer.remember(TARGET, turns, List.of(), Optional.empty());

        assertFalse(done.isDone());
        assertEquals(1, requests.size());
        assertEquals(LanguageModelRequest.Intent.CONVERSATION_MEMORY, requests.getFirst().intent());
        assertEquals(ACTOR, requests.getFirst().actorId());
        assertEquals(List.of(Optional.of(PLAYER)), chargedTo);
        assertTrue(requests.getFirst().input().contains("Juniper"));
        assertTrue(stored.isEmpty());

        answer(new ConversationMemory("Sam told me he is a mapmaker from Larkspur.", "personal", false),
                new ConversationMemory("Sam asked me to tell no one he lost his horse Juniper.", "animals", true));

        assertTrue(done.isDone());
        assertEquals(List.of(
                new Stored(ACTOR, CHARACTER, source(turns.getLast(), 0), "Sam told me he is a mapmaker from Larkspur.",
                        PLAYER, "personal", false),
                new Stored(ACTOR, CHARACTER, source(turns.getLast(), 1),
                        "Sam asked me to tell no one he lost his horse Juniper.", PLAYER, "animals", true)), stored);
        assertEquals(List.of("Conversation memory: outcome=kept count=2 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=stored" + IDS), lines);
    }

    @Test
    void theRequestIsToldWhatTheCharacterAlreadyRemembersOfThePlayer() {
        writer.remember(TARGET, List.of(turn(1, "Hello again.", "Hello.")),
                List.of("Sam told me he is a mapmaker from Larkspur."), Optional.empty());

        assertTrue(requests.getFirst().input().contains(
                "\"already_remembered\":[\"Sam told me he is a mapmaker from Larkspur.\"]"));
    }

    @Test
    void aChangedOpinionOfThePlayerIsStoredAsAMemoryOfItsOwnAndAnUnchangedOneIsNot() {
        List<PublishedDialogue> turns = List.of(turn(1, "Take this hoe, I have a spare.", "That is generous."));

        writer.remember(TARGET, turns, List.of(), Optional.of("Sam is a stranger I know little of."));
        assertTrue(requests.getFirst().input().contains("\"opinion_so_far\":\"Sam is a stranger I know little of.\""));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(new ConversationMemory("Sam offered me an iron hoe.", "work", false)),
                "Sam is open-handed and I think well of him.").toJson()));

        assertEquals(List.of(
                new Stored(ACTOR, CHARACTER, source(turns.getLast(), 0), "Sam offered me an iron hoe.", PLAYER, "work", false),
                new Stored(ACTOR, CHARACTER, new ActorMemorySource(UUID.nameUUIDFromBytes(
                        (turns.getLast().turnId() + ":opinion").getBytes(StandardCharsets.UTF_8)),
                        ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, turns.getLast().publishedAt()),
                        "Sam is open-handed and I think well of him.", PLAYER, ConversationRecollection.OPINION, false)),
                stored);
        assertEquals(List.of("Conversation memory: outcome=kept count=1 opinion=changed name=none views=0 promises=0 settled=0 folded=0 code=stored" + IDS), lines);

        stored.clear();
        lines.clear();
        writer.remember(TARGET, List.of(turn(2, "Morning.", "Morning.")), List.of(),
                Optional.of("Sam is open-handed and I think well of him."));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "Sam is open-handed and I think well of him.").toJson()));
        writer.remember(TARGET, List.of(turn(3, "Morning.", "Morning.")), List.of(),
                Optional.of("Sam is open-handed and I think well of him."));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(),
                ConversationRecollection.NOTHING.toJson()));

        assertTrue(stored.isEmpty(), "the view it already held is not stored again, and an empty one does not erase it");
        assertEquals(List.of("Conversation memory: outcome=nothing count=0 opinion=unchanged name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=unchanged name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS), lines);
    }

    @Test
    void breadOfferAndSpokenAgreementCannotBecomeAGiftReceiptOrChangeRegardForReceivingIt() {
        var turns = List.of(turn(1, "I can give you some bread if you are hard up on coin.", "Thank you."),
                turn(2, "deal", "That is kind."), turn(3, "no that is for you.", "I understand."),
                turn(4, "that was a gift.", "Very kind."));
        writer.remember(TARGET, turns, List.of(), Optional.empty());
        var spoken = new ConversationMemory("The traveller offered me a loaf of bread.", "other", false);
        var advice = new ConversationMemory("The traveller gave me advice about bread.", "other", false);
        var mistaken = new ConversationMemory("They handed me a loaf of bread.", "other", false);
        var opinion = "The traveller is generous and chatty, and gave me bread freely when I had meant to pay for it.";
        var result = new ConversationRecollection(List.of(spoken, advice, mistaken), opinion, "", List.of(),
                List.of(), Optional.of(ConversationRecollection.Regard.LIKED), "", Optional.empty());
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), result.toJson()));
        assertEquals(List.of(spoken.text(), advice.text()), stored.stream().map(Stored::summary).toList());
        assertTrue(requests.getFirst().instruction().contains("Record the offer as an offer."));
    }

    @Test
    void anOpinionAloneIsWorthKeepingAndOneThatSpeaksAsSoftwareIsNot() {
        writer.remember(TARGET, List.of(turn(1, "Out of my way, peasant.", "Mind your tongue.")), List.of(), Optional.empty());
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(),
                new ConversationRecollection(List.of(), "Sam is rude and I want little to do with him.").toJson()));
        writer.remember(TARGET, List.of(turn(2, "Hello.", "Hello.")), List.of(), Optional.empty());
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(),
                new ConversationRecollection(List.of(), "As an AI model I hold no opinion of Sam.").toJson()));

        assertEquals(1, stored.size());
        assertEquals(ConversationRecollection.OPINION, stored.getFirst().topic());
        assertEquals(List.of("Conversation memory: outcome=kept count=0 opinion=changed name=none views=0 promises=0 settled=0 folded=0 code=stored" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS), lines);
    }

    @Test
    void noTurnsAskNothingAndLeaveNoLine() {
        assertTrue(writer.remember(TARGET, List.of(), List.of(), Optional.empty()).isDone());

        assertTrue(requests.isEmpty());
        assertTrue(lines.isEmpty());
    }

    @Test
    void aReplyWithNothingWorthKeepingStoresNothing() {
        CompletableFuture<Void> empty = writer.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty());
        answer();
        CompletableFuture<Void> software = writer.remember(TARGET, List.of(turn(2, "Hello.", "Hello.")), List.of(), Optional.empty());
        answer(new ConversationMemory("As an AI language model, I recall nothing.", "other", false));

        assertTrue(empty.isDone());
        assertTrue(software.isDone());
        assertTrue(stored.isEmpty());
        assertEquals(List.of("Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS), lines);
    }

    @Test
    void aRequestThatFailsOrIsRefusedIsLoggedWithItsCodeAndNeverRetried() {
        CompletableFuture<Void> refused = writer.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty());
        answers.get(0).complete(LanguageModelResult.unavailable(requests.get(0), "spend_player_rate"));
        CompletableFuture<Void> full = writer.remember(TARGET, List.of(turn(2, "Hello.", "Hello.")), List.of(), Optional.empty());
        answers.get(1).complete(LanguageModelResult.unavailable(requests.get(1), "Generation capacity is exhausted."));
        CompletableFuture<Void> lost = writer.remember(TARGET, List.of(turn(3, "Hello.", "Hello.")), List.of(), Optional.empty());
        answers.get(2).completeExceptionally(new IllegalStateException("private transport detail"));
        CompletableFuture<Void> unreadable = writer.remember(TARGET, List.of(turn(4, "Hello.", "Hello.")), List.of(), Optional.empty());
        answers.get(3).complete(LanguageModelResult.completed(requests.get(3), "My name is Bob."));

        assertTrue(refused.isDone() && full.isDone() && lost.isDone() && unreadable.isDone());
        assertEquals(4, requests.size(), "nothing is asked twice");
        assertTrue(stored.isEmpty());
        assertEquals(List.of("Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=spend_player_rate" + IDS,
                "Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=generation_capacity_is_exhausted_" + IDS,
                "Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=request_failed" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS), lines);
    }

    @Test
    void aGeneratorThatThrowsOrAnswersNothingIsAFailedRequest() {
        ConversationMemoryWriter throwing = new ConversationMemoryWriter((request, player) -> {
            throw new IllegalStateException("closed");
        }, (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> null, lines::add);
        ConversationMemoryWriter silent = new ConversationMemoryWriter((request, player) -> null,
                (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> null, lines::add);

        assertTrue(throwing.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty()).isDone());
        assertTrue(silent.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty()).isDone());

        assertEquals(List.of("Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=request_failed" + IDS,
                "Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=request_failed" + IDS), lines);
    }

    @Test
    void aMemoryThatCannotBeStoredIsReportedAndTheOthersAreKept() {
        CompletableFuture<MemoryWriteResult> slow = new CompletableFuture<>();
        writes.add(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        writes.add(slow);
        writes.add(CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT));

        CompletableFuture<Void> done = writer.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty());
        answer(new ConversationMemory("One.", "other", false), new ConversationMemory("Two.", "other", false),
                new ConversationMemory("Three.", "other", false));

        assertFalse(done.isDone(), "the batch settles only when every write has");
        assertTrue(lines.isEmpty());
        slow.completeExceptionally(new IllegalStateException("private storage detail"));
        assertTrue(done.isDone());
        assertEquals(3, stored.size());
        assertEquals(List.of("Conversation memory: outcome=failed count=1 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=write_failed" + IDS), lines);
    }

    @Test
    void aStoreThatThrowsOrALoggerThatThrowsLeavesTheBatchSettled() {
        ConversationMemoryWriter refusing = new ConversationMemoryWriter((request, player) -> {
            requests.add(request);
            return CompletableFuture.completedFuture(LanguageModelResult.completed(request,
                    new ConversationRecollection(List.of(new ConversationMemory("One.", "other", false)), "").toJson()));
        }, (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> {
            throw new IllegalStateException("closed");
        }, line -> {
            lines.add(line);
            throw new IllegalStateException("logger failed");
        });

        assertTrue(refusing.remember(TARGET, List.of(turn(1, "Hello.", "Hello.")), List.of(), Optional.empty()).isDone());

        assertEquals(List.of("Conversation memory: outcome=failed count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=write_failed" + IDS), lines);
    }

    @Test
    void theNameAPlayerGaveIsStoredAsAMemoryOfItsOwnAndOnlyWhenTheirOwnWordsHeldIt() {
        List<PublishedDialogue> introduced = List.of(turn(1, "Good day. They call me Garrick.", "Well met, Garrick."));
        writer.remember(TARGET, introduced, List.of(), Optional.empty(), Optional.empty());
        named("Garrick");

        assertEquals(1, stored.size());
        Stored name = stored.getFirst();
        assertEquals("Garrick", name.summary());
        assertEquals(ConversationRecollection.NAME, name.topic());
        assertEquals(PLAYER, name.counterpart());
        assertFalse(name.confidential());
        assertEquals(UUID.nameUUIDFromBytes((introduced.getLast().turnId() + ":name").getBytes(StandardCharsets.UTF_8)),
                name.source().sourceId());
        assertTrue(requests.getFirst().instruction().contains("has not been told this player's name before"));

        writer.remember(TARGET, List.of(turn(2, "A fine morning.", "It is.")), List.of(), Optional.empty(),
                Optional.empty());
        named("Aldous");

        assertEquals(1, stored.size(), "a name the player never said is the model's invention and is dropped");
        assertEquals(List.of("Conversation memory: outcome=kept count=0 opinion=none name=learned views=0 promises=0 settled=0 folded=0 code=stored" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS),
                lines);
    }

    @Test
    void aNameItAlreadyKnowsIsNotStoredAgainAndANewOneReplacesIt() {
        List<PublishedDialogue> again = List.of(turn(1, "It is Garrick again.", "So it is."));
        writer.remember(TARGET, again, List.of(), Optional.empty(), Optional.of("Garrick"));
        named("garrick");
        assertTrue(stored.isEmpty(), "the same name, however it is written, is nothing new");
        assertTrue(requests.getFirst().instruction().contains("knows this player as Garrick"));

        writer.remember(TARGET, List.of(turn(2, "Morning.", "Morning.")), List.of(), Optional.empty(),
                Optional.of("Garrick"));
        named("");
        assertTrue(stored.isEmpty(), "a name is told once: storage keeps it, and nothing writes it afresh");

        writer.remember(TARGET, List.of(turn(3, "In truth my name is Aldous.", "Is it now.")), List.of(),
                Optional.empty(), Optional.of("Garrick"));
        named("Aldous");
        assertEquals(List.of("Aldous"), stored.stream().map(Stored::summary).toList());
        assertEquals(List.of(
                "Conversation memory: outcome=nothing count=0 opinion=none name=kept views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS,
                "Conversation memory: outcome=nothing count=0 opinion=none name=kept views=0 promises=0 settled=0 folded=0 code=nothing_worth_keeping" + IDS,
                "Conversation memory: outcome=kept count=0 opinion=none name=learned views=0 promises=0 settled=0 folded=0 code=stored" + IDS), lines);
    }

    @Test
    void aViewOfSomebodyThePlayerSpokeOfIsStoredUnderTheirNameAndNotAtAllWithSharingOff() {
        List<PublishedDialogue> turns = List.of(turn(1, "Hilda cheats at the scales, and so does Edmund.", "Do they."));
        String reply = "{\"memories\":[],\"opinion\":\"\",\"name\":\"\",\"views\":["
                + "{\"of\":\"Hilda\",\"opinion\":\"The traveller says Hilda cheats at the scales, and I half believe it.\"},"
                + "{\"of\":\"Edmund\",\"opinion\":\"A cheat too, by the traveller's account.\"}]}";

        writer.remember(TARGET, turns, ConversationMemoryPrompt.Known.NOTHING);
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), reply));

        assertEquals(2, stored.size());
        Stored hilda = stored.get(0);
        assertEquals("The traveller says Hilda cheats at the scales, and I half believe it.", hilda.summary());
        assertEquals(ConversationRecollection.REPUTE, hilda.topic());
        assertEquals(ai.epic.minds.memory.NameKey.id("Hilda").orElseThrow(), hilda.counterpart(),
                "kept under the name, not under the player who told it");
        assertFalse(hilda.confidential());
        assertEquals("Of Edmund: A cheat too, by the traveller's account.", stored.get(1).summary(),
                "a stored view always holds the name it is of");
        assertEquals(List.of("Conversation memory: outcome=kept count=0 opinion=none name=none views=2 promises=0 settled=0 folded=0 code=stored" + IDS),
                lines);

        List<Stored> kept = new ArrayList<>();
        ConversationMemoryWriter silent = new ConversationMemoryWriter((request, player) ->
                CompletableFuture.completedFuture(LanguageModelResult.completed(request, reply)),
                (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> {
                    kept.add(new Stored(actorId, characterId, source, summary, counterpart, topic, confidential));
                    return CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
                }, lines::add, false);
        silent.remember(TARGET, turns, ConversationMemoryPrompt.Known.NOTHING);
        assertTrue(kept.isEmpty(), "with sharing between players off, talk shapes no view of anybody");
        assertTrue(lines.getLast().contains("outcome=nothing"));
    }

    @Test
    void aFailedPaidReceiptIsNeverAcknowledgedAsDurable() {
        writes.add(CompletableFuture.failedFuture(new java.sql.SQLException("fixture unknown receipt write")));
        var acknowledgement = writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), new PaidTalk.Offer(UUID.randomUUID(), "Rowan", 1, 2, java.time.Instant.EPOCH), NOON);
        assertTrue(acknowledgement.isCompletedExceptionally(), "Lost/failed SQL acknowledgement must block resale");
    }

    @Test
    void aConflictingPaidReceiptIsNeverAcknowledgedAsDurable() {
        writes.add(CompletableFuture.completedFuture(MemoryWriteResult.SOURCE_CONFLICT));
        var acknowledgement = writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), new PaidTalk.Offer(UUID.randomUUID(), "Rowan", 1, 2, java.time.Instant.EPOCH), NOON);
        assertTrue(acknowledgement.isCompletedExceptionally(), "A different stored source is not this purchase receipt");
    }

    @Test
    void onlyAnAcceptedOrDuplicateCurrentCharacterReceiptAcknowledgesThePurchase() {
        var sale = new PaidTalk.Offer(UUID.randomUUID(), "Rowan", 1, 2, java.time.Instant.EPOCH);
        writes.add(CompletableFuture.completedFuture(MemoryWriteResult.DUPLICATE));
        assertDoesNotThrow(() -> writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), sale, NOON).join());
        writes.add(CompletableFuture.completedFuture(MemoryWriteResult.STALE_BINDING));
        assertThrows(java.util.concurrent.CompletionException.class, () -> writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), sale, NOON).join());
        assertTrue(requests.isEmpty());
    }

    @Test
    void aPaidTellingLeavesAReceiptWithItsBuyerAskingNoModelAndOneLineWhateverBecomesOfIt() {
        UUID ana = UUID.fromString("00000000-0000-4000-8000-000000000007");
        PaidTalk.Offer sale = new PaidTalk.Offer(ana, "Ana", 2, 3, java.time.Instant.EPOCH);

        assertTrue(writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), sale, NOON).isDone());

        assertTrue(requests.isEmpty(), "a receipt is a fact, written by code");
        assertEquals(List.of(new Stored(ACTOR, CHARACTER, PaidTalkReceipt.source(CHARACTER, PLAYER, ana, NOON), "Ana", PLAYER,
                PaidTalkReceipt.TOPIC, false)), stored, "kept with the buyer, under the name the telling was sold by");
        ActorMemoryEntry kept = new ActorMemoryEntry(ACTOR, CHARACTER, stored.getFirst().source(), "Ana", NOON,
                Optional.of(PLAYER), Optional.of(PaidTalkReceipt.TOPIC), false, java.util.Optional.empty());
        assertTrue(PaidTalkReceipt.isAbout(kept, ana), "whom it was about is read back from its source");
        assertFalse(stored.getFirst().summary().contains(ana.toString()), "and stands nowhere a prompt could read it");
        assertEquals(List.of("Paid talk receipt: outcome=kept" + IDS), lines);

        CompletableFuture<MemoryWriteResult> slow = new CompletableFuture<>();
        writes.add(slow);
        CompletableFuture<Void> done = writer.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), sale, NOON.plusSeconds(60));
        assertFalse(done.isDone());
        slow.completeExceptionally(new IllegalStateException("private storage detail"));
        assertTrue(done.isDone());
        assertEquals("Paid talk receipt: outcome=failed" + IDS, lines.getLast());
        assertFalse(stored.get(1).source().sourceId().equals(stored.getFirst().source().sourceId()),
                "a second sale of the same telling is a receipt of its own");

        ConversationMemoryWriter refusing = new ConversationMemoryWriter((request, player) -> null,
                (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> {
                    throw new IllegalStateException("closed");
                }, line -> {
                    lines.add(line);
                    throw new IllegalStateException("logger failed");
                });
        assertTrue(refusing.sold(TARGET.actorId(), TARGET.characterId(), TARGET.playerId(), sale, NOON).isDone(), "a store or a logger that throws leaves it settled");
        assertEquals("Paid talk receipt: outcome=failed" + IDS, lines.getLast());
    }

    @Test
    void aLongTalkIsDueByItsTurnsOrByHowMuchWasSaid() {
        assertFalse(ConversationMemoryWriter.dueFor(0, 0));
        assertFalse(ConversationMemoryWriter.dueFor(ConversationMemoryWriter.MAX_TURNS - 1,
                ConversationMemoryWriter.MAX_CHARACTERS - 1));
        assertTrue(ConversationMemoryWriter.dueFor(ConversationMemoryWriter.MAX_TURNS, 0));
        assertTrue(ConversationMemoryWriter.dueFor(1, ConversationMemoryWriter.MAX_CHARACTERS));
        int longestTurn = PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS + PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS;
        assertTrue(ConversationMemoryWriter.MAX_CHARACTERS + longestTurn <= LanguageModelRequest.MAX_INPUT_CHARACTERS,
                "a stretch that was not yet due still fits one request after one more turn of the longest kind");
    }

    /** Completes the newest request with these memories in their wire form. */
    @Test
    void aFoldAskedForIsStoredReachingAsFarAsTheNewestMemoryItFolds() {
        Instant through = NOON.minusSeconds(3_600);
        MemoryFold due = new MemoryFold(List.of("Sam told me of the mill."), Optional.empty(), through, java.util.Set.of(new UUID(99, 1)));
        writer.remember(TARGET, List.of(turn(1, "Hello again.", "Welcome back.")),
                new ConversationMemoryPrompt.Known(List.of(), Optional.empty(), Optional.of("Sam"), java.util.Map.of(),
                        Optional.empty(), List.of(), List.of(), java.util.Map.of(), Optional.of(due)));
        assertEquals(due.context(), requests.getLast().context());
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "", "", List.of(), List.of(), Optional.empty(), "Sam knows the old mill well.").toJson()));

        assertEquals(1, stored.size());
        assertEquals(ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE, stored.getFirst().topic());
        assertEquals("Sam knows the old mill well.", stored.getFirst().summary());
        assertEquals(through, stored.getFirst().source().occurredAt());
        assertEquals(Optional.of(due.coveredSources()), storedCoverage.getFirst());
        assertEquals(PLAYER, stored.getFirst().counterpart());
        assertEquals(List.of("Conversation memory: outcome=kept count=0 opinion=none name=kept views=0 promises=0 "
                + "settled=0 folded=1 code=stored" + IDS), lines);
    }

    @Test
    void aChangedOpinionKeepsItsRegardBesideIt() {
        writer.remember(TARGET, List.of(turn(1, "I brought you bread.", "Bless you.")), List.of(), Optional.empty());
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "Sam is a kind soul.", "", List.of(), List.of(),
                Optional.of(ConversationRecollection.Regard.FRIEND)).toJson()));

        assertEquals(List.of(ConversationRecollection.OPINION, ConversationRecollection.REGARD),
                stored.stream().map(Stored::topic).toList());
        assertEquals("liked", stored.get(1).summary(), "one talk moves a regard one step from neutral, whatever it says");
        assertEquals(PLAYER, stored.get(1).counterpart());

        stored.clear();
        writer.remember(TARGET, List.of(turn(2, "More bread for you.", "You are a true friend.")),
                new ConversationMemoryPrompt.Known(List.of(), Optional.of("Sam is a kind soul."), Optional.empty(),
                        java.util.Map.of(), Optional.empty(), List.of(), List.of(), java.util.Map.of(), Optional.empty(),
                        Optional.of(ConversationRecollection.Regard.LIKED)));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "Sam is the best of friends.", "", List.of(), List.of(),
                Optional.of(ConversationRecollection.Regard.FRIEND)).toJson()));
        assertEquals("friend", stored.getLast().summary());

        stored.clear();
        writer.remember(TARGET, List.of(turn(3, "Hello.", "Hello, friend.")),
                new ConversationMemoryPrompt.Known(List.of(), Optional.of("Sam is the best of friends."),
                        Optional.empty(), java.util.Map.of(), Optional.empty(), List.of(), List.of(), java.util.Map.of(),
                        Optional.empty(), Optional.of(ConversationRecollection.Regard.FRIEND)));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "Sam is a dear friend.", "", List.of(), List.of(),
                Optional.of(ConversationRecollection.Regard.FRIEND)).toJson()));
        assertEquals(List.of(ConversationRecollection.OPINION), stored.stream().map(Stored::topic).toList(),
                "a regard that stays where it stood is not stored again");
        assertEquals("Conversation memory: outcome=kept count=0 opinion=changed name=none views=0 promises=0 "
                + "settled=0 folded=0 code=stored" + IDS, lines.getFirst());
    }

    @Test
    void aPromiseMadeInTheTalkIsKeptAndAnOpenOneItSettledIsClosedByCode() {
        ActorMemoryEntry open = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(5, 1),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), "Sam promised to bring me three wheat.",
                NOON, Optional.of(PLAYER), Optional.of(ai.epic.minds.memory.ConversationMemory.PROMISE), false, java.util.Optional.empty());
        List<PublishedDialogue> turns = List.of(turn(1, "Here is the wheat I promised.", "Thank you kindly."),
                turn(2, "Will you mend my lantern by Sunday?", "I will mend your lantern by Sunday, Sam."));
        ConversationMemoryPrompt.Known known = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.of("Sam"), java.util.Map.of(), Optional.empty(), List.of(), List.of(open), java.util.Map.of());

        writer.remember(TARGET, turns, known);
        assertTrue(requests.getFirst().input().contains("\"open_promises\":[{\"promise\":\"p1\""));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(new ConversationMemory("I promised Sam to mend his lantern by Sunday.", ai.epic.minds.memory.ConversationMemory.PROMISE,
                                false),
                        new ConversationMemory("I promised Sam a diamond sword.", ai.epic.minds.memory.ConversationMemory.PROMISE, false)),
                "", "", List.of(), List.of(new ConversationRecollection.Settled("p1", true),
                new ConversationRecollection.Settled("p2", false))).toJson()));

        assertEquals(2, stored.size());
        assertEquals(ai.epic.minds.memory.ConversationMemory.PROMISE, stored.get(0).topic());
        Stored closed = stored.get(1);
        assertEquals(ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED, closed.topic());
        assertEquals(PLAYER, closed.counterpart());
        assertEquals("Sam promised to bring me three wheat. That promise was kept.", closed.summary());
        assertEquals(ai.epic.minds.memory.ConversationRecollection.settledPromiseSourceId(open.source().sourceId()), closed.source().sourceId());
        assertEquals(List.of("Conversation memory: outcome=kept count=1 opinion=none name=kept views=0 promises=1 "
                + "settled=1 folded=0 code=stored" + IDS), lines);
    }

    @Test
    void aKeptPromiseOfGoodsClosesOnlyAgainstAHandOverSinceItWasMade() {
        List<List<ActorMemoryEntry>> receipts = new ArrayList<>();
        ConversationMemoryWriter checked = new ConversationMemoryWriter((request, player) -> {
            requests.add(request);
            CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
            answers.add(answer);
            return answer;
        }, (actorId, characterId, source, summary, counterpart, topic, confidential, foldedSources) -> {
            stored.add(new Stored(actorId, characterId, source, summary, counterpart, topic, confidential));
            return CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        }, lines::add, true, java.util.Set.of("acacia log", "oak log", "wheat"),
                (character, player) -> CompletableFuture.completedFuture(receipts.getLast()));
        ActorMemoryEntry open = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(5, 2),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON),
                "The traveller promised to fetch acacia logs for the animal pen.", NOON, Optional.of(PLAYER),
                Optional.of(ai.epic.minds.memory.ConversationMemory.PROMISE), false, java.util.Optional.empty());
        ConversationMemoryPrompt.Known known = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.empty(), java.util.Map.of(), Optional.empty(), List.of(), List.of(open), java.util.Map.of());
        String kept = new ConversationRecollection(List.of(), "", "", List.of(),
                List.of(new ConversationRecollection.Settled("p1", true))).toJson();

        // Only the player's word, and an older gift of the same goods: the promise stays open.
        receipts.add(List.of(deal("A player gave me 10 acacia log.", NOON.minusSeconds(60))));
        checked.remember(TARGET, List.of(turn(1, "I brought the logs I owed you.", "Thank you.")), known);
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), kept));
        assertTrue(stored.isEmpty(), "an unbacked promise of goods is not closed");
        assertEquals(List.of("Conversation memory: outcome=nothing count=0 opinion=none name=none views=0 promises=0 "
                + "settled=0 folded=0 code=nothing_worth_keeping" + IDS), lines);

        // Oak logs are not the acacia logs promised; acacia logs given after the promise was made back it.
        receipts.add(List.of(deal("A player gave me 30 oak log.", NOON.plusSeconds(30)),
                deal("A player gave me 30 acacia log. I received the gift through the gift window.",
                NOON.plusSeconds(60))));
        checked.remember(TARGET, List.of(turn(2, "There you are, thirty logs.", "Thank you kindly.")), known);
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), kept));
        assertEquals(List.of(ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED),
                stored.stream().map(Stored::topic).toList());
        assertEquals("Conversation memory: outcome=kept count=0 opinion=none name=none views=0 promises=0 "
                + "settled=1 folded=0 code=stored" + IDS, lines.getLast());
    }

    private static ActorMemoryEntry deal(String summary, Instant at) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.OBSERVED_EVENT, at), summary, at, Optional.of(PLAYER),
                Optional.of(ai.epic.minds.memory.PlayerDealRecord.TOPIC), false, java.util.Optional.empty());
    }

    @Test
    void aMeetingAgreedAtAnOfferedPlaceIsStoredInCodesOwnWordsAndNoneWithoutPlaces() {
        List<PublishedDialogue> turns = List.of(turn(1, "Meet me at the bell at noon?", "Aye, at the bell at noon."));
        ConversationMemoryPrompt.Known offered = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.of("Sam"), java.util.Map.of(), Optional.empty(), List.of(), List.of(), java.util.Map.of(),
                Optional.empty(), Optional.empty(), List.of("the village bell", "home"));
        String agreed = new ConversationRecollection(List.of(), "", "", List.of(), List.of(), Optional.empty(), "",
                Optional.of(new ConversationRecollection.Meeting("the village bell", "noon"))).toJson();

        writer.remember(TARGET, turns, offered);
        assertTrue(requests.getLast().input().contains("\"places_you_could_meet\":[\"the village bell\",\"home\"]"));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), agreed));
        assertEquals(1, stored.size());
        assertEquals(ai.epic.minds.memory.AppointmentAgreement.TOPIC, stored.getFirst().topic());
        assertEquals("We agreed to meet at the village bell at noon.", stored.getFirst().summary());
        assertEquals(PLAYER, stored.getFirst().counterpart());
        assertEquals(List.of("Conversation memory: outcome=kept count=0 opinion=none name=kept views=0 promises=0 "
                + "settled=0 folded=0 meeting=1 code=stored" + IDS), lines);

        stored.clear();
        writer.remember(TARGET, List.of(turn(2, "Meet me at the bell at noon?", "Aye.")), List.of(), Optional.empty());
        assertTrue(!requests.getLast().input().contains("places_you_could_meet"), "meetings off: no places offered");
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), agreed));
        assertEquals(List.of(), stored, "a meeting at a place not offered is not kept");
    }

    @Test
    void aPromiseMadeInConfidenceIsSettledInConfidence() {
        ActorMemoryEntry secret = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(5, 2),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), "I promised Sam to keep his map hidden.",
                NOON, Optional.of(PLAYER), Optional.of(ai.epic.minds.memory.ConversationMemory.PROMISE), true, java.util.Optional.empty());
        ConversationMemoryPrompt.Known known = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.of("Sam"), java.util.Map.of(), Optional.empty(), List.of(), List.of(secret), java.util.Map.of());
        writer.remember(TARGET, List.of(turn(1, "You kept my map hidden, thank you.", "As I promised.")), known);
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "", "", List.of(), List.of(new ConversationRecollection.Settled("p1", true))).toJson()));

        assertEquals(ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED, stored.getLast().topic());
        assertTrue(stored.getLast().confidential(), "settling a confidence never makes it gossip");
    }

    @Test
    void aFoldThatRetellsWhatTheResidentToldThePlayerOfOthersIsDropped() {
        MemoryFold due = new MemoryFold(List.of("Sam asked after the mill."), Optional.empty(), NOON.minusSeconds(60), java.util.Set.of(new UUID(99, 1)));
        String told = "Hilda told me in confidence that she stole the miller's grey ram last winter.";
        writer.remember(TARGET, List.of(turn(1, "Any news?", "Hilda stole the miller's grey ram last winter.")),
                new ConversationMemoryPrompt.Known(List.of(), Optional.empty(), Optional.of("Sam"), java.util.Map.of(),
                        Optional.empty(), List.of(told), List.of(), java.util.Map.of(), Optional.of(due)));
        answers.getLast().complete(LanguageModelResult.completed(requests.getLast(), new ConversationRecollection(
                List.of(), "", "", List.of(), List.of(), Optional.empty(),
                "Sam knows that Hilda stole the miller's grey ram last winter.").toJson()));

        assertTrue(stored.stream().noneMatch(memory -> ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE.equals(memory.topic())),
                "what it told this player of others is no knowledge of this player: " + stored);
    }

    private void answer(ConversationMemory... memories) {
        int index = answers.size() - 1;
        answers.get(index).complete(LanguageModelResult.completed(requests.get(index),
                new ConversationRecollection(List.of(memories), "").toJson()));
    }

    /** Completes the newest request with no memory, no opinion and this name. */
    private void named(String name) {
        int index = answers.size() - 1;
        answers.get(index).complete(LanguageModelResult.completed(requests.get(index),
                "{\"memories\":[],\"opinion\":\"\",\"name\":\"" + name + "\"}"));
    }

    private static ActorMemorySource source(PublishedDialogue last, int index) {
        return new ActorMemorySource(
                UUID.nameUUIDFromBytes((last.turnId() + ":memory:" + index).getBytes(StandardCharsets.UTF_8)),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, last.publishedAt());
    }

    private static PublishedDialogue turn(int index, String player, String resident) {
        return new PublishedDialogue(new UUID(7, index), ACTOR, CHARACTER, PLAYER, "Sam", player, resident,
                NOON.plusSeconds(index));
    }
}
