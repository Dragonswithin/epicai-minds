package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ResidentNatures}: each listed resident's words are the ones the
 * conversation code itself decides by ({@link PaidTalk#sells}, {@link PaidTalk#sellsConfidences},
 * the lowest gossip passing nothing on, {@link FirstWords#quiet}), the list is bounded and ends with
 * its count, and a line holds no player's name. Natures are drawn from character ids, so the test
 * searches ids for the natures it needs; no Paper server, storage or model is touched.
 */
final class ResidentNaturesTest {
    private static final Pattern LINE = Pattern.compile("^Nature: (?<name>\\S+) role=(?<role>\\S+) schedule=(?<schedule>\\S+)"
            + " free=(?<free>yes|no) talks_of_people=(?<talks>yes|no) sells_talk=(?<sells>yes|no)"
            + " sells_confidences=(?<confidences>yes|no) gossip=\\S+ discretion=\\S+ entity=(?<entity>[0-9a-f-]{36})$");

    @Test
    void eachWordIsTheOneTheConversationCodeDecidesBy() {
        for (long seed = 1; seed <= 200; seed++) {
            UUID character = new UUID(seed, seed * 31);
            ResidentStrangers.Candidate candidate = candidate(new UUID(9, seed), character, "Lucy", "forester",
                    "NIGHT_OWL", seed % 3 != 0);
            Matcher line = LINE.matcher(ResidentNatures.line(candidate));
            assertTrue(line.matches(), ResidentNatures.line(candidate));
            PersonaTraits nature = PersonaTraits.of(character);
            assertEquals(PaidTalk.sells(nature) ? "yes" : "no", line.group("sells"));
            assertEquals(PaidTalk.sells(nature) && PaidTalk.sellsConfidences(nature) ? "yes" : "no",
                    line.group("confidences"));
            assertEquals(nature.level(PersonaTraits.Trait.GOSSIP) == PersonaTraits.Level.VERY_LOW ? "no" : "yes",
                    line.group("talks"));
            assertEquals(seed % 3 != 0 ? "yes" : "no", line.group("free"), "a sleeping resident is not free");
            assertEquals("night_owl", line.group("schedule"));
            assertEquals("forester", line.group("role"));
            assertEquals(new UUID(9, seed).toString(), line.group("entity"));
        }
    }

    @Test
    void everyKindAScenarioNeedsIsFoundAmongEnoughResidents() {
        boolean looseTongueThatSells = false;
        boolean neverTalksOfPeople = false;
        boolean sellsNothing = false;
        for (long seed = 1; seed <= 400; seed++) {
            String line = ResidentNatures.line(candidate(new UUID(9, seed), new UUID(seed, 7), "Paige", "baker",
                    "STANDARD", true));
            looseTongueThatSells |= line.contains("sells_confidences=yes");
            neverTalksOfPeople |= line.contains("talks_of_people=no");
            sellsNothing |= line.contains("sells_talk=no");
        }
        assertTrue(looseTongueThatSells && neverTalksOfPeople && sellsNothing);
    }

    @Test
    void theListIsBoundedEndsWithItsCountAndNamesNoPlayer() {
        List<ResidentStrangers.Candidate> found = new ArrayList<>();
        for (int index = 0; index < ResidentNatures.MOST_LISTED + 3; index++) {
            found.add(candidate(new UUID(9, index), new UUID(index, 3), "Resident" + index, "weaver", "STANDARD", true));
        }

        List<String> lines = ResidentNatures.lines(found);

        assertEquals(ResidentNatures.MOST_LISTED + 1, lines.size());
        assertEquals("Natures: " + ResidentNatures.MOST_LISTED + " of " + found.size(), lines.getLast());
        assertTrue(lines.getFirst().startsWith("Nature: Resident0 role=weaver"), "nearest first");
        assertTrue(lines.stream().noneMatch(line -> line.contains("Sam")), "no player's name");
        assertEquals(List.of("Natures: 0 of 0"), ResidentNatures.lines(List.of()));
    }

    private static ResidentStrangers.Candidate candidate(UUID entity, UUID character, String name, String role,
                                                         String schedule, boolean awake) {
        return new ResidentStrangers.Candidate(entity, new VillagerMindContext(UUID.randomUUID(), character, name, role,
                "female", "v", schedule, Optional.of(new VillagerMindContext.Activity("ACTIVE",
                true, awake ? "ACTIVE" : "SLEEPING", !awake, "IDLE", 1L, Optional.empty(), false)), ApiOutcome.SUCCESS,
                "ok", role, List.of(), VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN));
    }
}
