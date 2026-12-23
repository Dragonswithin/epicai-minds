package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link VillageRenaming}: a typed name is judged as a model's is, no other can be
 * set, each change is stored, told to the owner of model-written names and logged with who made it, and
 * one the village's owner does not take leaves no trace.
 *
 * <p>The villages are {@link RecordedVillages}; {@link VillageNames} is a mock, whose own test shows what
 * it does with a name that was thrown away. What the callers say of an answer is
 * {@link MindsOperatorCommandTest}'s and the AI tools' {@code NameVillageTest}'s to show.
 */
final class VillageRenamingTest {
    private static final UUID SOMEWHERE = UUID.randomUUID();
    private final RecordedVillages villages = new RecordedVillages();
    private final VillageNames naming = mock(VillageNames.class);
    private final List<String> lines = new ArrayList<>();
    private final VillageRenaming renaming = new VillageRenaming(() -> Optional.of(villages), naming, lines::add);
    private final UUID operator = UUID.randomUUID();

    @Test
    void aTypedNameIsCutToPlainCharactersAndJudgedAsAModelsIs() {
        VillageNamePort.Standing north = renaming.at(SOMEWHERE, 0, 64, 0).orElseThrow();

        assertEquals(new VillageNamePort.Standing("north", Optional.of("Stonewatch"), List.of("Dry Creek")), north);
        assertEquals(Optional.of("Pine Watch"), renaming.accepted(north, " Pine Watch "));
        assertEquals(Optional.of("Caf Rouge"), renaming.accepted(north, "Café Rouge"));
        assertEquals(Optional.of("Stonewatch"), renaming.accepted(north, "Stonewatch"), "its own name is not taken");
        for (String refused : List.of("dry creek", "Dry Creek", "pinewatch", "Pine2", "A Name Of Four", "Village", "é")) {
            assertEquals(Optional.empty(), renaming.accepted(north, refused), refused);
        }
    }

    @Test
    void onlyAnAcceptedNameCanBeSet() {
        VillageNamePort.Standing north = renaming.at(SOMEWHERE, 0, 64, 0).orElseThrow();

        for (String unjudged : List.of("Dry Creek", "pinewatch", " Pine Watch ", "Café Rouge")) {
            assertThrows(IllegalArgumentException.class, () -> renaming.set(north, unjudged, Optional.empty()), unjudged);
        }

        assertEquals(new RecordedVillages().names, villages.names);
        assertTrue(lines.isEmpty());
        verifyNoInteractions(naming);
    }

    @Test
    void eachChangeIsStoredToldAndLoggedWithWhoMadeIt() {
        assertTrue(renaming.set(renaming.at(SOMEWHERE, 0, 64, 0).orElseThrow(), "Pine Watch", Optional.of(operator)));
        assertEquals(Optional.of("Pine Watch"), villages.names.get("north"));
        verify(naming).forget("north", Optional.empty());

        assertTrue(renaming.clear(renaming.at(SOMEWHERE, 0, 64, 0).orElseThrow(), operator));
        assertEquals(Optional.empty(), villages.names.get("north"));
        verify(naming).forget("north", Optional.of("Pine Watch"));

        Map<String, Optional<String>> names = renaming.names().orElseThrow();
        assertTrue(renaming.set(VillageNamePort.Standing.among("east", names), "Marrowfield", Optional.empty()));
        assertEquals(Optional.of("Marrowfield"), villages.names.get("east"));
        verify(naming).forget("east", Optional.empty());

        assertEquals(List.of(
                "Village name: outcome=set code=operator village=north player=" + operator + " name=Pine Watch",
                "Village name: outcome=cleared code=operator village=north player=" + operator,
                "Village name: outcome=set code=assistant village=east name=Marrowfield"), lines);
    }

    @Test
    void aChangeThatIsNotTakenLeavesNoTraceAndWithoutAnOwnerThereIsNoVillage() {
        VillageNamePort.Standing north = renaming.at(SOMEWHERE, 0, 64, 0).orElseThrow();
        villages.refuses = true;

        assertFalse(renaming.set(north, "Pine Watch", Optional.of(operator)));
        assertFalse(renaming.clear(north, operator));

        assertEquals(new RecordedVillages().names, villages.names);
        assertTrue(lines.isEmpty());
        verifyNoInteractions(naming);
        VillageRenaming nobody = VillageRenaming.none();
        assertTrue(nobody.at(SOMEWHERE, 0, 64, 0).isEmpty());
        assertTrue(nobody.names().isEmpty());
        assertFalse(nobody.set(north, "Pine Watch", Optional.empty()));
    }
}
