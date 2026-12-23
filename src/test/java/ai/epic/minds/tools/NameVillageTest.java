package ai.epic.minds.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.LanguageModelSettings;
import ai.epic.minds.runtime.dialogue.MindsOperatorCommand;
import ai.epic.minds.runtime.dialogue.PlayerDialogueSettings;
import ai.epic.minds.runtime.dialogue.RecordedVillages;
import ai.epic.minds.runtime.dialogue.ReplyDiagnosis;
import ai.epic.minds.runtime.dialogue.VillageNamePrompt;
import ai.epic.minds.runtime.dialogue.VillageNames;
import ai.epic.minds.runtime.dialogue.VillageRenaming;
import ai.epic.minds.tools.ToolFailure.Code;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Takes {@code name_village} from the plan to the change and back, as {@link ToolSocket} does through
 * {@link ToolPlans}: what a plan shows, that it changes nothing, the state afterwards, its undo, every
 * refusal, a state that moved on between plan and change, a change that is not taken, and that
 * {@code /minds village name} decides the same for the same words.
 *
 * <p>The rules ({@link VillageRenaming}) and the command are the real ones, over one set of villages in
 * memory ({@link RecordedVillages}). How Villagers stores a name is Villagers' own to show. No server,
 * database or model takes part.
 */
final class NameVillageTest {
    private final RecordedVillages villages = new RecordedVillages();
    private final List<String> lines = new ArrayList<>();
    private final VillageRenaming renaming = new VillageRenaming(() -> Optional.of(villages), VillageNames.none(), lines::add);
    private final List<String> log = new ArrayList<>();
    private final ToolPlans plans = new ToolPlans(Duration.ofMinutes(10), new Logger(null, null) {
        @Override
        public void log(LogRecord entry) {
            log.add(entry.getLevel() + " " + entry.getMessage());
        }
    });
    private boolean active = true;
    private final ToolCatalog catalog = MindsTools.catalog(ToolAccess.FULL, "0.2.0-test", mock(Server.class),
            new PlayerDialogueSettings(true, 8, 4, 6), new LanguageModelSettings(Optional.empty(), Optional.empty()),
            () -> active ? Optional.of(new MindsTools.Live(mock(ActorMindService.class), mock(ReplyDiagnosis.class),
                    (character, talkText, limit, offset) -> null, () -> null, renaming)) : Optional.empty(), Clock.systemUTC());
    /** Held here because a {@link Location} keeps its world only weakly. */
    private final World world = mock(World.class);
    private final Player operator = mock(Player.class);
    private MindsOperatorCommand command;

    @BeforeEach
    void anOperatorInTheNorth() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(server.isPrimaryThread()).thenReturn(true);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(operator.getUniqueId()).thenReturn(UUID.randomUUID());
        when(operator.hasPermission("epicai.minds.admin")).thenReturn(true);
        when(operator.getLocation()).thenReturn(new Location(world, 0.5, 64, 0.5));
        command = new MindsOperatorCommand(plugin, player -> Optional.empty(),
                id -> ApiResult.failure(ApiOutcome.NOT_FOUND, "not_resident", "none"), player -> List.of(), 6, renaming);
    }

    @Test
    void aPlanShowsWhatWillBeDifferentAndHowToUndoItAndChangesNothing() throws Exception {
        Map<String, Object> plan = plan("north", "Testwick");

        assertEquals("The village Stonewatch (north) will be called Testwick. Its residents use the name from their next answer on.",
                plan.get("effect"));
        assertEquals(state("north", "Stonewatch"), plan.get("before"));
        assertEquals("Call name_village for the same village with the name Stonewatch.", plan.get("undo"));
        assertEquals(false, plan.get("permanent"));
        assertUntouched();
    }

    @Test
    void anAppliedPlanGivesTheNameAndItsUndoBringsTheOldOneBack() throws Exception {
        Map<String, Object> done = name("north", "Testwick");

        assertEquals(state("north", "Stonewatch"), done.get("before"));
        assertEquals(state("north", "Testwick"), done.get("after"));
        assertEquals(Optional.of("Testwick"), villages.names.get("north"));
        assertEquals(Optional.of("Dry Creek"), villages.names.get("south"), "no other village is touched");
        assertEquals(List.of("Village name: outcome=set code=assistant village=north name=Testwick"), lines);
        assertEquals(1, log.size());
        assertTrue(log.getFirst().startsWith("INFO An AI assistant changed something: name_village"), log.getFirst());

        name("north", "Stonewatch");
        assertEquals(new RecordedVillages().names, villages.names);
    }

    @Test
    void aVillageWithoutANameGetsItsFirstAndTheCommandTakesItAway() throws Exception {
        villages.here = "east";
        Map<String, Object> plan = plan("east", "Marrowfield");

        assertTrue(plan.get("effect").toString()
                .startsWith("The village east, which has no name yet, will be called Marrowfield."), plan.toString());
        assertEquals(state("east", null), plan.get("before"));
        assertTrue(plan.get("undo").toString().contains("/minds village rename"));
        assertTrue(plan.get("undo").toString().contains("costs one request"));

        assertEquals(state("east", "Marrowfield"), name("east", "Marrowfield").get("after"));
        operatorTypes("rename");
        assertEquals(new RecordedVillages().names, villages.names);
    }

    @Test
    void aPlanSaysWhenTheNameIsNotWhatWasGiven() throws Exception {
        String cut = plan("north", "Café Rouge").get("effect").toString();

        assertTrue(cut.contains("will be called Caf Rouge."), cut);
        assertTrue(cut.endsWith("a village's name keeps plain ASCII characters only."), cut);
        assertFalse(cut.contains("é"), cut);
        assertFalse(plan("north", " Pinewatch ").get("effect").toString().contains("ASCII"), "spaces around a name are no loss");
    }

    @Test
    void eachRefusalNamesItsReasonAndChangesNothing() {
        ToolFailure taken = refusal("north", "dry creek");
        assertEquals(Code.REFUSED, taken.code());
        assertTrue(taken.getMessage().contains(VillageNamePrompt.RULE), taken.getMessage());
        assertTrue(taken.getMessage().contains("residents shows the names other villages have"), taken.getMessage());
        for (String unsaidByTheRule : List.of("Village", "Ab")) {
            assertEquals(Code.REFUSED, refusal("north", unsaidByTheRule).code(), "the message adds these two to the rule");
        }
        ToolFailure already = refusal("north", "Stonewatch");
        assertEquals(Code.REFUSED, already.code());
        assertEquals("The village is called Stonewatch already.", already.getMessage());

        ToolFailure unknown = refusal("Stonewatch", "Testwick");
        assertEquals(Code.NOT_FOUND, unknown.code(), "a name is not an ID");
        assertTrue(unknown.getMessage().contains("residents gives the villageId"), unknown.getMessage());
        assertEquals(Code.INVALID_INPUT, assertThrows(ToolFailure.class, () -> call(Map.of("village", "north"))).code());

        villages.unreadable = true;
        ToolFailure away = refusal("north", "Testwick");
        assertEquals(Code.NOT_READY, away.code());
        assertTrue(away.getMessage().contains("EpicAI-Villagers"), away.getMessage());
        villages.unreadable = false;
        active = false;
        assertEquals(Code.NOT_READY, refusal("north", "Testwick").code(), "the plugin is still starting");
        assertUntouched();
    }

    @Test
    void aStateThatMovedOnSinceThePlanStopsTheChange() throws Exception {
        stopped(Code.CHANGED, () -> operatorTypes("name", "Lowmere"));
        stopped(Code.CHANGED, () -> operatorTypes("rename"));
        stopped(Code.REFUSED, () -> operatorTypes("name", "Testwick"));
        stopped(Code.REFUSED, () -> villages.names.put("south", Optional.of("Testwick")));
        stopped(Code.NOT_FOUND, () -> villages.names.remove("north"));
        stopped(Code.NOT_READY, () -> villages.unreadable = true);
    }

    @Test
    void whatVillagersDoesNotTakeIsSaidAndAStateNobodyAskedForIsAFault() throws Exception {
        villages.refuses = true;
        ToolFailure refused = assertThrows(ToolFailure.class, () -> name("north", "Testwick"));
        assertEquals(Code.NOT_READY, refused.code());
        assertTrue(refused.getMessage().contains("nothing was changed"), refused.getMessage());
        assertUntouched();

        // It was stored after all, for example when a listener of Villagers' failed afterwards: the state counts.
        villages.afterRename = () -> villages.names.put("north", Optional.of("Testwick"));
        assertEquals(state("north", "Testwick"), name("north", "Testwick").get("after"));
        villages.names.put("north", Optional.of("Stonewatch"));
        log.clear();

        villages.refuses = false;
        villages.forgets = true;
        villages.afterRename = () -> { };
        assertEquals(Code.FAILED, assertThrows(ToolFailure.class, () -> name("north", "Testwick")).code(), "nothing came of it");
        villages.forgets = false;
        villages.afterRename = () -> villages.names.put("north", Optional.of("Lowmere"));
        assertEquals(Code.FAILED, assertThrows(ToolFailure.class, () -> name("north", "Testwick")).code(), "it has a third name");
        villages.afterRename = () -> villages.unreadable = true;
        assertEquals(Code.FAILED, assertThrows(ToolFailure.class, () -> name("north", "Testwick")).code(), "it cannot be read back");
        assertEquals(3, log.size());
        assertTrue(log.stream().allMatch(line -> line.startsWith("WARNING A change by an AI assistant broke off: name_village")));
    }

    @Test
    void theCommandDecidesTheSameForTheSameWords() throws Exception {
        Map<String, Optional<String>> judged = new LinkedHashMap<>();
        judged.put("Pine Watch", Optional.of("Pine Watch"));
        judged.put("Pinewatch ", Optional.of("Pinewatch"));
        judged.put("O'Hara-Fell", Optional.of("O'Hara-Fell"));
        judged.put("Café Rouge", Optional.of("Caf Rouge"));
        for (String none : List.of("Dry Creek", "dry creek", "pinewatch", "Pine2", "Pine  Watch", "A Name Of Four", "Village", "Ab",
                "Minecraftia", "N".repeat(33))) {
            judged.put(none, Optional.empty());
        }
        for (Map.Entry<String, Optional<String>> each : judged.entrySet()) {
            Optional<String> expected = each.getValue().or(() -> Optional.of("Stonewatch"));

            villages.names.put("north", Optional.of("Stonewatch"));
            operatorTypes(("name " + each.getKey()).split(" "));
            assertEquals(expected, villages.names.get("north"), "the command: " + each.getKey());

            villages.names.put("north", Optional.of("Stonewatch"));
            if (each.getValue().isPresent()) {
                name("north", each.getKey());
            } else {
                assertEquals(Code.REFUSED, refusal("north", each.getKey()).code(), each.getKey());
            }
            assertEquals(expected, villages.names.get("north"), "the operation: " + each.getKey());
        }
        assertEquals(4, lines.stream().filter(line -> line.contains("code=operator")).count());
        assertEquals(4, lines.stream().filter(line -> line.contains("code=assistant")).count());
    }

    /** Plans the name Testwick for the north, lets something happen, and expects the change to stop there. */
    private void stopped(Code code, Runnable meanwhile) throws Exception {
        villages.unreadable = false;
        villages.names.clear();
        villages.names.putAll(new RecordedVillages().names);
        ToolCatalog.Call call = call(Map.of("village", "north", "name", "Testwick"));
        String plan = plans.propose(call).get("plan").toString();
        meanwhile.run();
        Map<String, Optional<String>> moved = Map.copyOf(villages.names);
        int reported = lines.size();

        assertEquals(code, assertThrows(ToolFailure.class, () -> plans.apply(plan, call, false)).code());

        assertEquals(moved, villages.names);
        assertEquals(reported, lines.size());
        assertTrue(log.isEmpty());
    }

    /** What an operator who stands in {@link RecordedVillages#here} types after {@code /minds village}. */
    private void operatorTypes(String... words) {
        List<String> arguments = new ArrayList<>(List.of("village"));
        arguments.addAll(List.of(words));
        command.onCommand(operator, mock(PluginCommand.class), "minds", arguments.toArray(String[]::new));
    }

    private Map<String, Object> name(String village, String name) throws Exception {
        return plans.apply(plan(village, name).get("plan").toString(), call(Map.of("village", village, "name", name)), false);
    }

    private Map<String, Object> plan(String village, String name) throws Exception {
        Map<String, Object> plan = plans.propose(call(Map.of("village", village, "name", name)));
        ToolJson.write(plan);
        return plan;
    }

    private ToolFailure refusal(String village, String name) {
        return assertThrows(ToolFailure.class, () -> plan(village, name), name);
    }

    private ToolCatalog.Call call(Map<String, Object> inputs) throws ToolFailure {
        return catalog.prepare("name_village", inputs, ToolAccess.FULL);
    }

    private void assertUntouched() {
        assertEquals(new RecordedVillages().names, villages.names);
        assertTrue(lines.isEmpty(), lines.toString());
        assertTrue(log.isEmpty(), log.toString());
    }

    private static Map<String, Object> state(String villageId, String name) {
        return ToolJson.object("villageId", villageId, "villageName", name);
    }
}
