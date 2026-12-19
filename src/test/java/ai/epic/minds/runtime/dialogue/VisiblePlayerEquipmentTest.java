package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The real sight-qualified types contract does not declassify quantities or private metadata. */
final class VisiblePlayerEquipmentTest {
    @Test
    void onlyFreshCompleteQualifiedSlotsAreKnownAndOtherMetadataDoesNotChangeThem() {
        var traits = equipment();
        var expected = VisiblePlayerEquipment.of(traits, Optional.of(100L), 100, 120);
        assertEquals("wheat seeds", expected.get("main_hand").getAsString());
        assertEquals("empty", expected.get("off_hand").getAsString());
        traits.put("hotbar", "minecraft:diamond:64");
        traits.put("backpack", "minecraft:nether_star:12");
        traits.put("visible_main_hand_count", "64");
        traits.put("item_custom_name", "secret canary");
        assertEquals(expected, VisiblePlayerEquipment.of(traits, Optional.of(100L), 100, 120));
        assertFalse(expected.toString().contains("64"));
    }

    @Test
    void staleFutureIncompleteUnqualifiedAndMalformedEquipmentAreUnknownRatherThanEmpty() {
        assertTrue(VisiblePlayerEquipment.of(equipment(), Optional.of(121L), 100, 120).has("unknown"));
        assertTrue(VisiblePlayerEquipment.of(equipment(), Optional.of(99L), 100, 120).has("unknown"));
        assertTrue(VisiblePlayerEquipment.of(equipment(), Optional.empty(), 100, 120).has("unknown"));
        var traits = equipment(); traits.remove("visible_off_hand");
        assertTrue(VisiblePlayerEquipment.of(traits, Optional.of(100L), 100, 120).has("unknown"));
        traits = equipment(); traits.put("visible_equipment", "unavailable");
        assertTrue(VisiblePlayerEquipment.of(traits, Optional.of(100L), 100, 120).has("unknown"));
        traits = equipment(); traits.put("visible_main_hand", "minecraft:wheat_seeds:64");
        assertTrue(VisiblePlayerEquipment.of(traits, Optional.of(100L), 100, 120).has("unknown"));
    }

    static HashMap<String, String> equipment() {
        return new HashMap<>(Map.of("visible_equipment", "types_only_counts_unknown", "visible_main_hand", "minecraft:wheat_seeds",
                "visible_off_hand", "minecraft:air", "visible_head", "minecraft:iron_helmet", "visible_chest", "minecraft:air",
                "visible_legs", "minecraft:air", "visible_feet", "minecraft:air"));
    }
}
