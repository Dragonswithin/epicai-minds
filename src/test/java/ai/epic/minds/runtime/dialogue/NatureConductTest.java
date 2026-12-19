package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import ai.epic.core.api.ApiOutcome;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks which of a character's traits become rules of conduct and in what order: none for a
 * plain character, ends before leanings, at most {@value NatureConduct#MOST}, never discretion,
 * gossip or shrewdness, and a distinct rule for every level of every other trait that speaks of no
 * price, consent or telling; and that the role text states
 * them under "Above all" with the rule that they decide its answers. Hand-built natures and drawn
 * ones; no model.
 */
final class NatureConductTest {
    @Test
    void aPlainCharacterGetsNoRulesAndNeitherDoesOneMarkedOnlyInWhatCodeDecides() {
        assertEquals(List.of(), NatureConduct.rules(nature(Map.of())));
        assertEquals(List.of(), NatureConduct.rules(nature(Map.of(Trait.DISCRETION, Level.VERY_LOW,
                Trait.GOSSIP, Level.VERY_HIGH, Trait.SHREWDNESS, Level.VERY_LOW))),
                "what is passed on of others and every price are decided before any prompt");
    }

    @Test
    void theEndsComeBeforeTheLeaningsAndNoMoreThanThreeAreGiven() {
        List<String> rules = NatureConduct.rules(nature(Map.of(
                Trait.GENEROSITY, Level.HIGH,
                Trait.SOCIABILITY, Level.LOW,
                Trait.COURAGE, Level.VERY_HIGH,
                Trait.CURIOSITY, Level.VERY_HIGH,
                Trait.TRUST, Level.HIGH,
                Trait.SHREWDNESS, Level.VERY_LOW)));

        assertEquals(List.of(
                "you make light of danger and are the first to offer to face it",
                "you love news of places visitors have seen and enjoy hearing their answers",
                "you are willing to give or lend a little to someone who needs it"), rules,
                "two ends in trait order, then the first leaning; the rest are left to the nature line");
        assertEquals(List.of("you doubt the word of anyone you have not met before and want proof before you help them"),
                NatureConduct.rules(nature(Map.of(Trait.TRUST, Level.VERY_LOW))));
    }

    @Test
    void everyLevelOfEveryTraitWithRulesHasItsOwn() {
        Set<String> seen = new HashSet<>();
        int count = 0;
        for (Trait trait : Trait.values()) {
            if (trait == Trait.DISCRETION || trait == Trait.GOSSIP || trait == Trait.SHREWDNESS) {
                continue;
            }
            for (Level level : List.of(Level.VERY_LOW, Level.LOW, Level.HIGH, Level.VERY_HIGH)) {
                List<String> rules = NatureConduct.rules(nature(Map.of(trait, level)));
                assertEquals(1, rules.size(), trait + " " + level);
                assertTrue(rules.getFirst().startsWith("you "), rules.getFirst());
                for (String forbidden : List.of("price", "pay", "consent", "agree", "secret", "tell", "gossip")) {
                    assertFalse(rules.getFirst().contains(forbidden), rules.getFirst() + " speaks of " + forbidden);
                }
                seen.add(rules.getFirst());
                count++;
            }
        }
        assertEquals(count, seen.size(), "no two levels share a rule");
    }

    @Test
    void theRoleTextGivesTheRulesUnderAboveAllAndSaysTheyDecideTheAnswers() {
        UUID character = null;
        for (long index = 1; character == null; index++) {
            UUID candidate = new UUID(91, index);
            if (!NatureConduct.rules(PersonaTraits.of(candidate)).isEmpty()) {
                character = candidate;
            }
        }
        String system = ResidentRolePrompt.system(new VillagerMindContext(UUID.randomUUID(), character, "Mara",
                "farmer", "female", "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed"));

        assertTrue(system.contains("- Above all, whatever you are asked: "
                + String.join("; ", NatureConduct.rules(PersonaTraits.of(character))) + ".\n"));
        assertTrue(system.indexOf("- Your nature:") < system.indexOf("- Above all"));
        assertTrue(system.contains("What \"Above all\" says is how you treat this visitor."));

        UUID plain = null;
        for (long index = 1; plain == null; index++) {
            UUID candidate = new UUID(92, index);
            if (NatureConduct.rules(PersonaTraits.of(candidate)).isEmpty()) {
                plain = candidate;
            }
        }
        assertFalse(ResidentRolePrompt.system(new VillagerMindContext(UUID.randomUUID(), plain, "Tom", "guard", "male",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed")).contains("- Above all"));
    }

    /** A nature in the middle on every trait but the given ones. */
    private static PersonaTraits nature(Map<Trait, Level> marked) {
        EnumMap<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, marked.getOrDefault(trait, Level.MIDDLE));
        }
        return new PersonaTraits(levels, "gentle", List.of("animals", "the old tales"));
    }
}
