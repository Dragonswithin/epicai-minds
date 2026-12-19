package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link MemoryFold}: a fold falls due only past its threshold and folds only the
 * player's own talk beyond the newest kept, never a confidence or a kind kept apart; the request
 * carries it in its context; a reply is kept only when a fold was asked for; and a stored fold
 * stands in for what it covers in that player's prompt alone. Hand-made memories; no model runs.
 */
final class MemoryFoldTest {
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final UUID SAM = new UUID(1, 3);
    private static final UUID ANA = new UUID(1, 4);
    private static final Instant START = Instant.parse("2026-11-01T12:00:00Z");
    private int next;

    @Test
    void aFoldFallsDueOnlyPastItsThresholdAndFoldsOnlyWhatMayBeFolded() {
        List<ActorMemoryEntry> recalled = talk(SAM, MemoryFold.KEEP_NEWEST + MemoryFold.FOLD_AT - 1);
        assertEquals(Optional.empty(), MemoryFold.due(recalled, SAM));

        recalled = new ArrayList<>(recalled);
        recalled.add(stored(SAM, "Sam told me in secret where he hides his gold.", "personal", true, 100));
        recalled.add(stored(SAM, "Sam is a fair dealer.", ConversationRecollection.OPINION, false, 101));
        recalled.add(stored(ANA, "Ana told me of her goats.", "animals", false, 102));
        assertEquals(Optional.empty(), MemoryFold.due(recalled, SAM), "none of those three folds");

        recalled.add(stored(SAM, "Sam told me of the old mill.", "past", false, 103));
        MemoryFold due = MemoryFold.due(recalled, SAM).orElseThrow();
        assertEquals(MemoryFold.FOLD_AT, due.folded().size());
        assertEquals("Sam told me thing 6.", due.folded().getFirst(), "the newest six stay as they are");
        assertEquals(recalled.get(MemoryFold.KEEP_NEWEST).source().occurredAt(), due.through());
        assertEquals(Optional.empty(), due.soFar());
        assertTrue(JsonParser.parseString(due.context()).getAsJsonObject().getAsJsonArray("to_fold").size() > 0);
    }

    @Test
    void aStoredFoldStandsInForWhatItCoversToThatPlayerAloneAndIsNeverPassedOn() {
        List<ActorMemoryEntry> talk = talk(SAM, 20);
        ActorMemoryEntry fold = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(8, 1),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, talk.get(6).source().occurredAt()),
                "Sam is a mapmaker from Larkspur who trades wool.", START.plusSeconds(10_000), Optional.of(SAM),
                Optional.of(ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE), false, Optional.of(talk.subList(6, talk.size()).stream()
                        .map(memory -> memory.source().sourceId()).collect(java.util.stream.Collectors.toSet())));
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        recalled.add(fold);
        recalled.addAll(talk);

        TurnMemories toSam = TurnMemories.select(recalled, SAM, nature(), true, "Hello again.");
        assertTrue(toSam.remembered().contains(fold));
        assertTrue(toSam.remembered().stream().noneMatch(memory -> memory.summary().equals("Sam told me thing 7.")),
                "what the fold covers is not shown beside it");
        assertTrue(toSam.metBefore());
        assertFalse(MemoryFold.due(recalled, SAM).isPresent(), "six newer and nothing more to fold");

        TurnMemories toAna = TurnMemories.select(recalled, ANA, nature(), true, "What do you know of Sam?");
        assertTrue(toAna.hearsay().stream().noneMatch(memory -> memory == fold), "a fold is never passed on");
    }

    @Test
    void aReplysFoldIsKeptOnlyWhenOneWasAskedFor() {
        assertEquals(Optional.of("Sam trades wool."), MemoryFold.accepted(" Sam trades wool. "));
        assertEquals(Optional.empty(), MemoryFold.accepted(""));
        assertEquals(Optional.empty(), MemoryFold.accepted("x".repeat(ActorMemoryEntry.MAX_SUMMARY_CHARACTERS + 1)));
        assertEquals(Optional.empty(), MemoryFold.accepted("As an AI language model I cannot."));

        DialogueTarget target = new DialogueTarget(ACTOR, CHARACTER, new UUID(1, 9), SAM, "Sam", "Mara");
        List<PublishedDialogue> turns = List.of(new PublishedDialogue(new UUID(7, 1), ACTOR, CHARACTER, SAM, "Sam",
                "Hello again.", "Welcome back.", START));
        String reply = new ConversationRecollection(List.of(), "", "", List.of(), List.of(), Optional.empty(),
                "Sam trades wool at the well.").toJson();
        MemoryFold due = MemoryFold.due(talk(SAM, 18), SAM).orElseThrow();
        ConversationMemoryPrompt.Known asked = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.empty(), Map.of(), Optional.empty(), List.of(), List.of(), Map.of(), Optional.of(due));
        assertEquals("Sam trades wool at the well.",
                ConversationMemoryPrompt.accepted(reply, turns, "Mara", asked).knownOfThem());
        assertEquals("", ConversationMemoryPrompt.accepted(reply, turns, "Mara", ConversationMemoryPrompt.Known.NOTHING)
                .knownOfThem());
        String overlong = new ConversationRecollection(List.of(new ai.epic.minds.memory.ConversationMemory(
                "Sam said hello again.", "personal", false)), "", "", List.of(), List.of(), Optional.empty(),
                "Sam trades wool. ".repeat(25)).toJson();
        ConversationRecollection kept = ConversationMemoryPrompt.accepted(overlong, turns, "Mara", asked);
        assertEquals("", kept.knownOfThem(), "a fold too long to store is dropped");
        assertEquals(1, kept.memories().size(), "and the rest of the reply is kept");
        assertEquals(due.context(), ConversationMemoryPrompt.request(target, turns, asked).context());
        assertEquals("", ConversationMemoryPrompt.request(target, turns).context());
    }

    @Test
    void aFoldThatCarriesAConfidenceIsDroppedByCode() {
        List<ActorMemoryEntry> recalled = new ArrayList<>(talk(SAM, 18));
        recalled.add(stored(SAM, "Sam told me in confidence he buried silver coins under the old willow.", "personal",
                true, -30));
        MemoryFold due = MemoryFold.due(recalled, SAM).orElseThrow();
        assertEquals(List.of("Sam told me in confidence he buried silver coins under the old willow."),
                due.confidences());
        assertFalse(due.context().contains("willow"), "a confidence is never sent with the fold");

        assertTrue(due.leaks("Sam talks of many things and buried coins by a willow.", List.of()));
        assertFalse(due.leaks("Sam told me many things, thing 6 and thing 7 among them.", List.of()),
                "words the folded memories hold themselves are no leak");
        assertTrue(due.leaks("Sam keeps a lantern in his cellar.", List.of("Sam told me his lantern hides in the cellar.")),
                "a confidence of the same reply counts too");

        DialogueTarget target = new DialogueTarget(ACTOR, CHARACTER, new UUID(1, 9), SAM, "Sam", "Mara");
        List<PublishedDialogue> turns = List.of(new PublishedDialogue(new UUID(7, 2), ACTOR, CHARACTER, SAM, "Sam",
                "Hello again.", "Welcome back.", START));
        ConversationMemoryPrompt.Known asked = new ConversationMemoryPrompt.Known(List.of(), Optional.empty(),
                Optional.empty(), Map.of(), Optional.empty(), List.of(), List.of(), Map.of(), Optional.of(due));
        String leaking = new ConversationRecollection(List.of(), "", "", List.of(), List.of(), Optional.empty(),
                "Sam is a quiet man who buried silver coins under a willow.").toJson();
        assertEquals("", ConversationMemoryPrompt.accepted(leaking, turns, "Mara", asked).knownOfThem());
        assertTrue(ConversationMemoryPrompt.request(target, turns, asked).context().contains("to_fold"));
    }

    /** So many memories of a player's talk, newest first, "thing 0" the newest. */
    private List<ActorMemoryEntry> talk(UUID with, int count) {
        List<ActorMemoryEntry> memories = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            memories.add(stored(with, "Sam told me thing " + index + ".", "other", false, -index));
        }
        return memories;
    }

    private ActorMemoryEntry stored(UUID with, String text, String topic, boolean confidential, int minutes) {
        Instant when = START.plusSeconds(60L * minutes + 6_000);
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, when), text, when, Optional.of(with),
                Optional.of(topic), confidential, java.util.Optional.empty());
    }

    private static PersonaTraits nature() {
        Map<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.VERY_HIGH);
        }
        return new PersonaTraits(levels, "wry", List.of());
    }
}
