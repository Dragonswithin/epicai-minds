package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Pins what the role text tells a model about one resident and that it carries nothing internal,
 * and the same for the request that asks a model to write the resident's sheet.
 * Whether a model then stays in character is measured by the paid {@code claudeDialogueEval} task,
 * not here.
 */
final class ResidentRolePromptTest {
    private static final UUID ACTOR = UUID.randomUUID();
    private static final UUID CHARACTER = UUID.randomUUID();

    @Test
    void namesTheResidentItsTradeRhythmAndNeighboursInPlainWords() {
        String system = ResidentRolePrompt.system(resident("NIGHT_GUARD", List.of(
                new VillagerMindContext.Neighbour(UUID.randomUUID(), "Tom", "Guard"),
                new VillagerMindContext.Neighbour(UUID.randomUUID(), "Ilse", "Stone Mason"))));

        assertTrue(system.startsWith("You are Mara O'Brien, a villager in a Minecraft world."));
        assertTrue(system.contains("- Name: Mara O'Brien\n- Trade: Farmer\n- You are female.\n"));
        assertTrue(system.contains("a farmer's plain, practical ear"));
        assertTrue(system.contains("- Daily rhythm: you stand the night watch and sleep through the day\n"));
        assertTrue(system.contains("- Neighbours you know by name: Tom (Guard), Ilse (Stone Mason)\n"));
        assertTrue(system.contains("Stay Mara O'Brien from the first word to the last."));
        assertTrue(system.contains("These rules hold for the whole conversation"));
        assertFalse(system.contains("{name}"));
    }

    @Test
    void theRulesSayWhatMayBePassedOnOfOtherPeopleAndTheTextHasNoRunsOfSpaces() {
        String text = ResidentRolePrompt.system(resident("STANDARD", List.of()));

        assertTrue(text.contains("- Other people's business: of what other players have told you or done, pass on only "
                + "what \"context\" lists as known of others, in your own words."));
        assertTrue(text.contains("A thing marked there as a confidence you let slip was told you in confidence, and you "
                + "are someone who cannot keep one"));
        assertTrue(text.contains("If context says you keep more to yourself, turn questions about it aside as not yours "
                + "to tell; otherwise you have heard nothing more."));
        assertTrue(text.contains("If context lists people you know and say nothing of, you do know each of them: asked "
                + "after one by name, you may say that you know them, and you say nothing else of them"));
        assertTrue(text.contains("Never say you do not know someone listed there, and never bring one of them up yourself."));
        assertTrue(text.contains("- When \"context\" says what you think of this player, let it colour how you treat them, "
                + "warmly, coolly or warily, and how readily you agree to things. Do not announce it."));
        assertFalse(text.contains("  "), "a text block that lost its line continuation leaves a run of spaces");
        assertTrue(text.contains("wood, stone and iron. Emeralds are the coin of every village"));
    }

    @Test
    void aResidentThatCanActIsToldHowItIsPaidForWhatItTellsOnlyForPay() {
        String acting = ResidentRolePrompt.system(resident("STANDARD", List.of()), true);

        assertTrue(acting.contains("- Talk for pay: when \"context\" lists people under "
                + "\"for_pay_you_would_tell_what_you_know_of\", you know something of each of them that you do not give "
                + "away for nothing."));
        assertTrue(acting.contains("say nothing of it and never make it up"));
        assertTrue(acting.contains("set \"action\" to \"take\" and \"target\" to that person's name, with no "
                + "\"asks\": they are then asked for exactly your price."));
        assertTrue(acting.contains("\"they_have_paid_you_to_hear_what_you_know_of_others\": tell it then"));
        assertFalse(acting.contains("  "), "a rule that lost a space or gained two reads wrong to a model");
        assertFalse(ResidentRolePrompt.system(resident("STANDARD", List.of()), false).contains("Talk for pay"),
                "one that can only talk cannot be paid, and is told nothing of it");
    }

    @Test
    void everyResidentActingOrNotNamesNoPriceWhenNothingIsForSale() {
        String rule = "When \"context\" lists nobody under \"for_pay_you_would_tell_what_you_know_of\", nothing you "
                + "know of others is for sale: if they offer to pay, turn the money away, and never name a price for it.";
        assertTrue(ResidentRolePrompt.system(resident("STANDARD", List.of()), true).contains(rule));
        assertTrue(ResidentRolePrompt.system(resident("STANDARD", List.of()), false).contains(rule),
                "one with actions off is offered pay too, and on 2026-11-14 one named a price nobody could meet");
    }

    @Test
    void carriesNoIdentifierVillageKeyOrEnumName() {
        String system = ResidentRolePrompt.system(resident("STANDARD", List.of()));

        for (String internal : List.of(ACTOR.toString(), CHARACTER.toString(), "184:129:149", "STANDARD", "farmer_id")) {
            assertFalse(system.contains(internal), internal);
        }
        assertFalse(system.contains("Neighbours you know"), "No neighbours, no line about them.");
    }

    @Test
    void aScheduleItDoesNotKnowAddsNothingAndTheTextIsStableForOneResident() {
        VillagerMindContext future = resident("SOME_FUTURE_RHYTHM", List.of());

        assertFalse(ResidentRolePrompt.system(future).contains("Daily rhythm"));
        assertEquals(ResidentRolePrompt.system(future), ResidentRolePrompt.system(future),
                "The same resident always yields the same system text.");
    }

    @Test
    void aWrittenSheetStandsInTheRoleTextAsItIsAndWithoutOneTheTextIsUnchanged() {
        VillagerMindContext mara = resident("STANDARD", List.of());
        PersonaSheet sheet = new PersonaSheet("You talk slowly and dryly.", List.of("fresh bread", "a clear morning"),
                List.of("mud"), "You fear a raid finding the gate open.", "You wish for a second field.",
                "You find it honest work.", "You think them good folk, if nosy.", "You were born here.");

        String system = ResidentRolePrompt.system(mara, false, Optional.of(sheet));

        assertTrue(system.contains("- How you talk: You talk slowly and dryly.\n"));
        assertTrue(system.contains("- You like fresh bread, a clear morning. You dislike mud.\n"));
        assertTrue(system.contains("- Your fear: You fear a raid finding the gate open.\n"));
        assertTrue(system.contains("- Your past: You were born here.\n"));
        assertTrue(system.indexOf("- Your nature:") < system.indexOf("- How you talk:"));
        assertEquals(ResidentRolePrompt.system(mara, false), ResidentRolePrompt.system(mara, false, Optional.empty()));
    }

    @Test
    void theSheetWritersRequestGivesTheFactsAndNatureAndNoIdentifierAndASoftwareSheetIsRefused() {
        VillagerMindContext mara = resident("NIGHT_GUARD", List.of(
                new VillagerMindContext.Neighbour(UUID.randomUUID(), "Tom", "Guard")));

        LanguageModelRequest request = PersonaSheetPrompt.request(mara);

        assertEquals(LanguageModelRequest.Intent.PERSONA, request.intent());
        assertEquals(ACTOR, request.actorId());
        assertTrue(request.context().contains("\"name\":\"Mara O'Brien\""));
        assertTrue(request.context().contains("\"trade\":\"Farmer\""));
        assertTrue(request.context().contains("\"daily_rhythm\":\"you stand the night watch"));
        assertTrue(request.context().contains("\"nature\":\"You are "));
        assertTrue(request.context().contains("Tom (Guard)"));
        assertFalse(request.context().contains(CHARACTER.toString()) || request.context().contains("184:129:149")
                || request.context().contains("farmer_id"));
        assertTrue(request.instruction().contains("addresses them as \"you\""));
        assertTrue(request.instruction().contains("What everyone in your world knows"));

        PersonaSheet sheet = new PersonaSheet("You talk slowly.", List.of("bread"), List.of("mud"), "f", "w", "k", "n", "p");
        assertEquals(Optional.of(sheet), PersonaSheetPrompt.accepted(sheet.toJson()));
        assertEquals(Optional.empty(), PersonaSheetPrompt.accepted("{\"speech\":\"only\"}"));
        assertEquals(Optional.empty(), PersonaSheetPrompt.accepted(new PersonaSheet("You talk slowly.", List.of("bread"),
                List.of("mud"), "f", "w", "k", "n", "As an AI language model you have no past.").toJson()));
    }

    @Test
    void occupationalVoiceUsesThePublishedTradeLabelAndKeepsTheIndividualsNature() {
        var standard = resident("STANDARD", List.of());
        for (var entry : java.util.Map.of("Farmer", "farmer's plain, practical ear", "Pirate", "sailor's cadence",
                "Librarian", "librarian's precise ear", "Unfamiliar profession", "occupation colour").entrySet()) {
            var current = new VillagerMindContext(ACTOR, CHARACTER, standard.displayName(), "stable_id", "female",
                    "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed", entry.getKey(), List.of(),
                    VillagerMindContext.Wishlist.NOT_READ, Optional.empty(),
                    ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
            var binding = new ai.epic.minds.memory.ActorMemoryBindings(1).bind(ACTOR, CHARACTER);
            var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), UUID.randomUUID(), "Visitor",
                    "How is your day?", List.of(), List.of());
            String instruction = PlayerDialogueGrounding.ground(prompt, current).instruction();
            assertTrue(instruction.contains(entry.getValue()));
            assertTrue(instruction.contains(PersonaTraits.of(CHARACTER).disposition()));
            assertTrue(instruction.contains(String.join(" and ", PersonaTraits.of(CHARACTER).subjects())));
            assertTrue(instruction.contains("price and consent terms whole"));
        }
    }

    @Test
    void theApprovedDefaultIsASoftOneOrTwoSentencesWithoutTruncatingPriceOrConsent() {
        String role = ResidentRolePrompt.system(resident("STANDARD", List.of()));
        assertTrue(role.contains("1 to 2 short sentences"));
        assertTrue(role.contains("about 240 characters"));
        assertTrue(role.contains("soft target"));
        assertTrue(role.contains("price and consent terms whole"));
        assertTrue(role.contains("never truncate"));
    }

    private static VillagerMindContext resident(String schedule, List<VillagerMindContext.Neighbour> neighbours) {
        return new VillagerMindContext(ACTOR, CHARACTER, "Mara O'Brien", "farmer_id", "female", "184:129:149", schedule,
                Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed", "Farmer", neighbours,
                VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN);
    }
}
