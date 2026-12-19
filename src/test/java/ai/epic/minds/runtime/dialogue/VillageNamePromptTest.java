package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.LanguageModelRequest;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link VillageNamePrompt}: what a naming request tells a model and leaves out,
 * and which replies code keeps as a village's name. Nothing reads Villagers or a model; whether a
 * model writes a fitting name is the paid evaluation's to show.
 */
final class VillageNamePromptTest {
    private final UUID actor = UUID.randomUUID();

    @Test
    void theRequestTellsThePlainFactsOfTheVillageAndNothingElse() {
        Map<String, Integer> trades = new LinkedHashMap<>();
        trades.put("farmer", 4);
        trades.put("stone_mason", 1);
        VillageNamePort.Facts village = new VillageNamePort.Facts("113:86:-294", Optional.empty(),
                "minecraft:old_growth_pine_taiga", 23, 12, trades, Optional.of(9), true, false, true, true,
                Optional.of(new VillagePlacesPort.Neighbour(Optional.of("Dry Creek"), 412, "south-east")),
                List.of("Dry Creek", "Marrowfield"));

        LanguageModelRequest request = VillageNamePrompt.request(actor, village);

        assertEquals(LanguageModelRequest.Intent.VILLAGE_NAME, request.intent());
        assertEquals(actor, request.actorId(), "charged to the resident whose talk occasioned it");
        JsonObject context = JsonParser.parseString(request.context()).getAsJsonObject();
        assertEquals("old growth pine taiga", context.get("kind_of_country").getAsString());
        assertEquals(23, context.get("blocks_above_the_sea").getAsInt());
        assertEquals(12, context.get("people").getAsInt());
        assertEquals("{\"farmer\":4,\"stone mason\":1}", context.get("their_trades").toString());
        assertEquals(9, context.get("houses").getAsInt());
        assertEquals("[\"fields\",\"a wall, built or being built\",\"a meeting well with a bell\"]",
                context.get("it_has").toString());
        assertEquals("{\"name\":\"Dry Creek\",\"paces_away\":412,\"toward\":\"the south-east\"}",
                context.get("nearest_other_village").toString());
        assertEquals("[\"Dry Creek\",\"Marrowfield\"]", context.get("names_already_taken").toString());
        assertFalse((request.instruction() + request.context() + request.input()).contains("113:86"),
                "the key a name is stored under reaches no model");
        assertTrue(request.instruction().contains("names_already_taken"));
    }

    @Test
    void aVillageOfWhichLittleIsKnownIsStillAskedFor() {
        VillageNamePort.Facts bare = new VillageNamePort.Facts("v", Optional.empty(), "", -2, 0, Map.of(),
                Optional.empty(), false, false, false, false, Optional.empty(), List.of());

        JsonObject context = JsonParser.parseString(VillageNamePrompt.request(actor, bare).context()).getAsJsonObject();

        assertEquals("{\"blocks_above_the_sea\":-2,\"people\":0}", context.toString());
    }

    @Test
    void aPlainPlaceNameIsKeptAndATypographicApostropheMadePlain() {
        assertEquals(Optional.of("Pinewatch"), VillageNamePrompt.accepted("  Pinewatch ", List.of()));
        assertEquals(Optional.of("Dry Creek"), VillageNamePrompt.accepted("Dry Creek", List.of("Pinewatch")));
        assertEquals(Optional.of("Miller's Rest"), VillageNamePrompt.accepted("Miller’s Rest", List.of()));
        assertEquals(Optional.of("Stone-under-Hill"), VillageNamePrompt.accepted("Stone-under-Hill", List.of()));
        assertEquals(Optional.of("Ash on Water"), VillageNamePrompt.accepted("Ash on Water", List.of()));
    }

    @Test
    void whatIsNoNameAVillageMayCarryIsRefused() {
        for (String refused : List.of("", "Ox", "pinewatch", "Pinewatch.", "\"Pinewatch\"", "Pine  Watch", "Pinewatch 2",
                "The Village of Tall Pines", "Village", "The Town", "Unnamed", "New Minecraft", "Pine_Watch",
                "Pinewatch, a quiet place", "-Pinewatch", "Pinewatch-", "Pine'", "A".repeat(33), "Chatgpt Hollow",
                "Pinewatch#")) {
            assertEquals(Optional.empty(), VillageNamePrompt.accepted(refused, List.of()), refused);
        }
        assertEquals(Optional.empty(), VillageNamePrompt.accepted("Dry Creek", List.of("Pinewatch", "dry creek ")),
                "a name another village has, whatever its case");
    }
}
