package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Offline checks that a character's nature is stable, varied and worded for the role text, and
 * that {@link PersonaSettings} parses its one switch.
 *
 * <p>The spread check draws ten thousand identities from a seeded generator, so it is repeatable;
 * it guards the shape of the draw on every trait (most in the middle, few at the ends), not exact
 * shares. The pinned character is the one the paid evaluation speaks as, and five characters are
 * pinned as they were drawn before shrewdness became the twelfth trait, so that a trait added
 * later is seen to change nothing a character already has.
 */
final class PersonaTraitsTest {
    private static final UUID EVAL_CHARACTER = UUID.fromString("00000000-0000-4000-8000-00000000c001");

    @Test
    void theSameCharacterAlwaysHasTheSameNatureAndAnotherUsuallyDiffers() {
        PersonaTraits nature = PersonaTraits.of(EVAL_CHARACTER);
        assertEquals(nature, PersonaTraits.of(UUID.fromString(EVAL_CHARACTER.toString())));
        assertEquals(Level.MIDDLE, nature.generosity(), "the first two traits keep the places they were first drawn at:");
        assertEquals(Level.MIDDLE, nature.sociability(), "Villagers already holds them for every resident");
        assertEquals("cheerful", nature.temperament());
        assertEquals("You are cheerful by temper. You are in no hurry over your work; wary of people you do not know; "
                        + "tactful, and slow to give an unwelcome opinion; slow to talk about other people; easy over "
                        + "prices, and soon content with a deal. You like to talk about who is building what and the "
                        + "land hereabouts.", nature.nature(),
                "the draw is fixed arithmetic: a change here changes every resident's nature");

        Set<PersonaTraits> seen = new HashSet<>();
        Random ids = new Random(7);
        for (int index = 0; index < 200; index++) {
            seen.add(PersonaTraits.of(new UUID(ids.nextLong(), ids.nextLong())));
        }
        assertTrue(seen.size() > 195, "with twelve traits, two hundred characters are all but all different");
    }

    @Test
    void aTraitAddedLaterChangesNothingACharacterAlreadyHad() {
        // Each row: the character, its levels on the first eleven traits in their order (0 lowest to 4 highest),
        // its temper and its two subjects, as drawn on 2026-11-11 before the twelfth trait existed.
        String[][] drawn = {
                {"00000000-0000-4000-8000-00000000c001", "22212112221", "cheerful",
                        "who is building what", "the land hereabouts"},
                {"00000000-0000-0001-0000-000000000002", "22212131233", "patient",
                        "the weather and the seasons", "prices and a good bargain"},
                {"dbaf1952-e2c9-4943-ac46-88b8b5f6e461", "13212212224", "dour", "your own trade", "animals"},
                {"3f2b8c1e-7a64-4d0f-9b1a-5c6e7d8f9a0b", "31322220214", "cheerful", "food and cooking", "the old tales"},
                {"ffffffff-ffff-4fff-bfff-ffffffffffff", "10223233323", "dreamy", "who is building what", "animals"}};
        for (String[] row : drawn) {
            PersonaTraits nature = PersonaTraits.of(UUID.fromString(row[0]));
            StringBuilder levels = new StringBuilder();
            for (Trait trait : Trait.values()) {
                if (trait.ordinal() < row[1].length()) {
                    levels.append(nature.level(trait).ordinal());
                }
            }
            assertEquals(row[1], levels.toString(), row[0]);
            assertEquals(row[2], nature.temperament(), row[0]);
            assertEquals(List.of(row[3], row[4]), nature.subjects(), row[0]);
        }

        Set<Integer> places = new HashSet<>(Set.of(3, 13, 14)); // the temper and the two subjects
        for (Trait trait : Trait.values()) {
            assertTrue(places.add(PersonaTraits.place(trait)), trait + " is drawn where something else already is");
        }
        assertEquals(15, PersonaTraits.place(Trait.SHREWDNESS), "after the subjects, which were there first");
    }

    @Test
    void onEveryTraitMostCharactersAreNearTheMiddleAndFewAtTheEnds() {
        Map<Trait, Map<Level, Integer>> counts = new EnumMap<>(Trait.class);
        Random ids = new Random(42);
        for (int index = 0; index < 10_000; index++) {
            PersonaTraits traits = PersonaTraits.of(new UUID(ids.nextLong(), ids.nextLong()));
            for (Trait trait : Trait.values()) {
                counts.computeIfAbsent(trait, ignored -> new EnumMap<>(Level.class))
                        .merge(traits.level(trait), 1, Integer::sum);
            }
        }
        counts.forEach((trait, levels) -> {
            String shown = trait + " " + levels;
            assertTrue(levels.get(Level.MIDDLE) > 3_600 && levels.get(Level.MIDDLE) < 4_400, shown);
            assertTrue(levels.get(Level.LOW) > 1_700 && levels.get(Level.HIGH) > 1_700, shown);
            assertTrue(levels.get(Level.VERY_LOW) > 800 && levels.get(Level.VERY_LOW) < 1_200, shown);
            assertTrue(levels.get(Level.VERY_HIGH) > 800 && levels.get(Level.VERY_HIGH) < 1_200, shown);
        });
        assertEquals(0.1, Level.VERY_LOW.value());
        assertEquals(0.5, Level.MIDDLE.value());
        assertEquals(0.9, Level.VERY_HIGH.value());
    }

    @Test
    void theNatureNamesOnlyWhatMarksTheCharacterOutAndWhatItLikesToTalkAbout() {
        Map<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.MIDDLE);
        }
        assertEquals("You are wry by temper. You like to talk about animals and the old tales.",
                new PersonaTraits(levels, "wry", List.of("animals", "the old tales")).nature(),
                "a trait in the middle goes unsaid");

        levels.put(Trait.GENEROSITY, Level.VERY_LOW);
        levels.put(Trait.COURAGE, Level.HIGH);
        levels.put(Trait.GOSSIP, Level.VERY_HIGH);
        assertEquals("You are dour by temper. You are tight-fisted: you hate to part with anything, and it shows; "
                        + "steady when there is danger about; a great gossip: you love to pass on what you have heard. "
                        + "You like to talk about animals and the old tales.",
                new PersonaTraits(levels, "dour", List.of("animals", "the old tales")).nature());
    }

    @Test
    void everyCharacterLikesTwoDifferentSubjectsAndANatureNeedsEveryTrait() {
        Random ids = new Random(11);
        Set<String> subjects = new HashSet<>();
        for (int index = 0; index < 500; index++) {
            List<String> liked = PersonaTraits.of(new UUID(ids.nextLong(), ids.nextLong())).subjects();
            assertEquals(2, liked.size());
            assertTrue(!liked.get(0).equals(liked.get(1)), liked.toString());
            subjects.addAll(liked);
        }
        assertEquals(12, subjects.size(), "every subject is somebody's");
        assertThrows(IllegalArgumentException.class,
                () -> new PersonaTraits(Map.of(Trait.GENEROSITY, Level.LOW), "wry", List.of()));
    }

    @Test
    void everySubjectHasTheTopicWordAStoredMemoryUsesForIt() {
        assertEquals(List.of("trade", "animals"),
                new PersonaTraits(PersonaTraits.of(new UUID(1, 2)).levels(), "wry",
                        List.of("prices and a good bargain", "animals")).favouriteTopics());
        assertEquals(List.of("people", "past"),
                new PersonaTraits(PersonaTraits.of(new UUID(1, 2)).levels(), "wry",
                        List.of("your neighbours", "how things used to be")).favouriteTopics());
        List<String> topics = ai.epic.minds.memory.ConversationMemory.TOPICS;
        assertEquals(topics.subList(0, PersonaTraits.SUBJECT_TOPICS.length), List.of(PersonaTraits.SUBJECT_TOPICS),
                "the subjects a villager likes are the first topics a memory can have, in the same order");
        Random ids = new Random(5);
        for (int index = 0; index < 200; index++) {
            List<String> liked = PersonaTraits.of(new UUID(ids.nextLong(), ids.nextLong())).favouriteTopics();
            assertEquals(2, liked.size());
            assertTrue(topics.containsAll(liked), liked.toString());
        }
    }

    @Test
    void handingNaturesToVillagersIsOffUnlessSwitchedOnAndWritingSheetsIsOnUnlessSwitchedOff() {
        MemoryConfiguration config = new MemoryConfiguration();
        assertEquals(new PersonaSettings(false, true), PersonaSettings.from(config));
        config.set("personas.sync-dispositions", true);
        config.set("personas.write-sheets", false);
        assertEquals(new PersonaSettings(true, false), PersonaSettings.from(config));
        config.set("personas.write-sheets", "no");
        assertThrows(IllegalArgumentException.class, () -> PersonaSettings.from(config));
        config.set("personas.write-sheets", true);
        config.set("personas.sync-dispositions", "yes");
        assertThrows(IllegalArgumentException.class, () -> PersonaSettings.from(config));
        config.set("personas.sync-dispositions", true);
        assertEquals(new PersonaSettings(true, true, false), PersonaSettings.from(config), "relations are off by default");
        config.set("personas.sync-relations", true);
        assertEquals(new PersonaSettings(true, true, true), PersonaSettings.from(config));
        config.set("personas.sync-relations", "on");
        assertThrows(IllegalArgumentException.class, () -> PersonaSettings.from(config));
    }
}
