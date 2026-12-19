package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link CharacterSheets}: a stored sheet is read and never rewritten, a missing
 * one is written once and stored, writing is paced, and a failure leaves the character alone for a
 * while. Storage and the provider are futures the test completes by hand, the dispatcher is a queue
 * it drains, and the clock is a counter; nothing reads a database or a model.
 */
final class CharacterSheetsTest {
    private static final PersonaSheet SHEET = new PersonaSheet("You talk slowly and dryly.", List.of("fresh bread"),
            List.of("mud"), "You fear a raid.", "You wish for a second field.", "You find it honest work.",
            "You think them good folk.", "You were born here.");
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final ArrayDeque<Runnable> posted = new ArrayDeque<>();
    private final Map<UUID, CompletableFuture<Optional<PersonaSheet>>> loads = new HashMap<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> answers = new ArrayList<>();
    private final Map<UUID, PersonaSheet> saved = new HashMap<>();
    private final List<String> log = new ArrayList<>();
    private CompletableFuture<Boolean> nextSave = CompletableFuture.completedFuture(true);
    private final CompletableFuture<Map<UUID, PersonaSheet>> newest = new CompletableFuture<>();
    private final List<Integer> newestAsked = new ArrayList<>();
    private final CharacterSheets sheets = new CharacterSheets(
            character -> loads.computeIfAbsent(character, ignored -> new CompletableFuture<>()),
            limit -> {
                newestAsked.add(limit);
                return newest;
            },
            (character, sheet) -> {
                saved.put(character, sheet);
                return nextSave;
            },
            request -> {
                requests.add(request);
                CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
                answers.add(answer);
                return answer;
            }, posted::add, main::get, clock::get, log::add);
    private final VillagerMindContext mara = resident("Mara");

    @Test
    void aStoredSheetIsReadOnceAndNoModelIsAsked() {
        sheets.want(mara);
        sheets.want(mara);
        assertEquals(Optional.empty(), sheets.known(mara.characterId()), "nothing waits for a sheet");

        loads.get(mara.characterId()).complete(Optional.of(SHEET));
        drain();

        assertEquals(Optional.of(SHEET), sheets.known(mara.characterId()));
        assertTrue(requests.isEmpty());
        assertEquals(List.of(line("read", "stored", mara)), log);
        sheets.want(mara);
        assertEquals(1, loads.size(), "a known sheet is not read again");
    }

    @Test
    void storedSheetsAreReadAtStartSoTheFirstTurnHasOneWithoutAnyRead() {
        VillagerMindContext tom = resident("Tom");
        sheets.preload();
        assertEquals(List.of(CharacterSheets.MAX_KNOWN), newestAsked);
        assertEquals(Optional.empty(), sheets.known(mara.characterId()), "nothing waits for the read");

        Map<UUID, PersonaSheet> stored = new java.util.LinkedHashMap<>();
        stored.put(mara.characterId(), SHEET);
        newest.complete(stored);
        drain();

        assertEquals(Optional.of(SHEET), sheets.known(mara.characterId()));
        assertEquals(Optional.empty(), sheets.known(tom.characterId()));
        assertEquals(List.of("Character sheets: outcome=preloaded count=1"), log);
        sheets.want(mara);
        assertTrue(loads.isEmpty(), "a preloaded sheet is not read again");
        assertTrue(requests.isEmpty() && saved.isEmpty(), "reading at start asks no model and writes nothing");
    }

    @Test
    void aFailedReadAtStartLeavesEachCharacterToBeReadWhenWanted() {
        sheets.preload();
        newest.completeExceptionally(new IllegalStateException("database down"));
        drain();

        assertEquals(List.of("Character sheets: outcome=failed count=0"), log);
        sheets.want(mara);
        assertTrue(loads.containsKey(mara.characterId()));
    }

    @Test
    void comingNearReadsAStoredSheetButNeverWritesOne() {
        VillagerMindContext tom = resident("Tom");
        sheets.prefetch(mara);
        sheets.prefetch(tom);
        loads.get(mara.characterId()).complete(Optional.of(SHEET));
        loads.get(tom.characterId()).complete(Optional.empty());
        drain();

        assertEquals(Optional.of(SHEET), sheets.known(mara.characterId()));
        assertEquals(Optional.empty(), sheets.known(tom.characterId()));
        assertTrue(requests.isEmpty() && saved.isEmpty(), "coming near asks no model and writes nothing");
        loads.remove(tom.characterId());
        sheets.prefetch(tom);
        assertFalse(loads.containsKey(tom.characterId()), "a character known to have none is not read again");

        sheets.want(tom);
        loads.get(tom.characterId()).complete(Optional.empty());
        drain();
        assertEquals(LanguageModelRequest.Intent.PERSONA, requests.getFirst().intent(), "a talk still has one written");
    }

    @Test
    void aCharacterWithoutASheetHasOneWrittenStoredAndKept() {
        sheets.want(mara);
        loads.get(mara.characterId()).complete(Optional.empty());
        drain();

        LanguageModelRequest request = requests.getFirst();
        assertEquals(LanguageModelRequest.Intent.PERSONA, request.intent());
        assertEquals(mara.actorId(), request.actorId());
        assertTrue(request.context().contains("\"name\":\"Mara\"") && request.context().contains("\"trade\":\"farmer\""));
        assertFalse(request.context().contains(mara.characterId().toString()), "no identifier reaches the model");
        assertTrue(request.instruction().contains("Emeralds are the coin"), "the writer knows the world the villager lives in");

        answers.getFirst().complete(LanguageModelResult.completed(request, SHEET.toJson()));
        drain();

        assertEquals(SHEET, saved.get(mara.characterId()));
        assertEquals(Optional.of(SHEET), sheets.known(mara.characterId()));
        assertEquals(List.of(line("written", "stored", mara)), log);
    }

    @Test
    void sheetsAreWrittenOneAtATimeAndNoFasterThanTheInterval() {
        VillagerMindContext ilse = resident("Ilse");
        sheets.want(mara);
        sheets.want(ilse);
        loads.get(mara.characterId()).complete(Optional.empty());
        loads.get(ilse.characterId()).complete(Optional.empty());
        drain();
        assertEquals(1, requests.size(), "one sheet is in the making at a time");

        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), SHEET.toJson()));
        drain();
        sheets.want(ilse);
        loads.get(ilse.characterId()).complete(Optional.empty());
        drain();
        assertEquals(1, requests.size(), "and the next starts no sooner than the interval");

        clock.addAndGet(CharacterSheets.WRITE_INTERVAL_MILLIS);
        loads.remove(ilse.characterId());
        sheets.want(ilse);
        loads.get(ilse.characterId()).complete(Optional.empty());
        drain();
        assertEquals(2, requests.size());
        assertEquals(ilse.actorId(), requests.get(1).actorId());
    }

    @Test
    void aFailureLeavesTheCharacterAloneForAWhileThenItIsTriedAgain() {
        sheets.want(mara);
        loads.get(mara.characterId()).complete(Optional.empty());
        drain();
        answers.getFirst().complete(LanguageModelResult.unavailable(requests.getFirst(), "spend_actor_day"));
        drain();

        assertEquals(List.of(line("failed", "spend_actor_day", mara)), log);
        loads.clear();
        sheets.want(mara);
        assertTrue(loads.isEmpty(), "left alone: not even read again");

        clock.addAndGet(CharacterSheets.RETRY_MILLIS);
        sheets.want(mara);
        assertEquals(1, loads.size());

        loads.get(mara.characterId()).complete(Optional.empty());
        drain();
        answers.get(1).complete(LanguageModelResult.unavailable(requests.get(1), "model_sheet_parts"));
        drain();
        loads.clear();
        clock.addAndGet(CharacterSheets.RETRY_MILLIS);
        sheets.want(mara);
        assertTrue(loads.isEmpty(), "a second failure in a row waits twice as long");
        clock.addAndGet(CharacterSheets.RETRY_MILLIS);
        sheets.want(mara);
        assertEquals(1, loads.size());
    }

    @Test
    void aSheetThatSpeaksAsSoftwareOrCannotBeStoredIsNotKept() {
        sheets.want(mara);
        loads.get(mara.characterId()).complete(Optional.empty());
        drain();
        PersonaSheet leaking = new PersonaSheet("You talk like an AI language model.", List.of("bread"), List.of("mud"),
                "f", "w", "k", "n", "p");
        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), leaking.toJson()));
        drain();
        assertTrue(saved.isEmpty());
        assertEquals(List.of(line("failed", "sheet_refused", mara)), log);

        VillagerMindContext ilse = resident("Ilse");
        clock.addAndGet(CharacterSheets.WRITE_INTERVAL_MILLIS);
        nextSave = CompletableFuture.failedFuture(new IllegalStateException("storage down"));
        sheets.want(ilse);
        loads.get(ilse.characterId()).complete(Optional.empty());
        drain();
        answers.get(1).complete(LanguageModelResult.completed(requests.get(1), SHEET.toJson()));
        drain();
        assertEquals(Optional.empty(), sheets.known(ilse.characterId()), "a sheet that was not stored is not used");
        assertEquals(line("failed", "write_failed", ilse), log.getLast());
    }

    @Test
    void anotherWritersSheetStandsAndNothingHappensOffTheServerThreadOrWhenSwitchedOff() {
        sheets.want(mara);
        loads.get(mara.characterId()).complete(Optional.empty());
        drain();
        nextSave = CompletableFuture.completedFuture(false);
        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), SHEET.toJson()));
        drain();
        assertEquals(Optional.empty(), sheets.known(mara.characterId()), "the stored one is read at the next turn");
        assertEquals(List.of(line("kept", "already_written", mara)), log);

        VillagerMindContext ilse = resident("Ilse");
        main.set(false);
        sheets.want(ilse);
        assertFalse(loads.containsKey(ilse.characterId()));

        CharacterSheets off = CharacterSheets.none();
        off.want(ilse);
        assertEquals(Optional.empty(), off.known(ilse.characterId()));
    }

    private void drain() {
        while (!posted.isEmpty()) {
            posted.removeFirst().run();
        }
    }

    private static String line(String outcome, String code, VillagerMindContext resident) {
        return "Character sheet: outcome=" + outcome + " code=" + code + " character=" + resident.characterId()
                + " actor=" + resident.actorId();
    }

    private static VillagerMindContext resident(String name) {
        return new VillagerMindContext(UUID.randomUUID(), UUID.randomUUID(), name, "farmer", "female", "home",
                "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
    }
}
