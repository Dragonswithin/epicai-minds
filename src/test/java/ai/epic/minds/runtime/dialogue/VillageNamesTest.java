package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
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
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link VillageNames}: a village that has a name is left alone and not read
 * again, one without is named once and the name stored, naming is paced, a refused name or a
 * failure leaves the village alone for a while, a village named meanwhile keeps that name, and
 * one whose name an operator threw away is named afresh and differently;
 * and of {@link VillageNameSettings}, the operator's switch.
 * The village's owner is a map the test fills, the provider a future it completes by hand, the
 * dispatcher a queue it drains and the clock a counter; nothing reads Villagers or a model.
 */
final class VillageNamesTest {
    private final AtomicBoolean main = new AtomicBoolean(true);
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final ArrayDeque<Runnable> posted = new ArrayDeque<>();
    private final List<LanguageModelRequest> requests = new ArrayList<>();
    private final List<CompletableFuture<LanguageModelResult>> answers = new ArrayList<>();
    private final List<String> log = new ArrayList<>();
    private final Villages villages = new Villages();
    private Optional<VillageNamePort> port = Optional.of(villages);
    private final VillageNames names = new VillageNames(() -> port, request -> {
        requests.add(request);
        CompletableFuture<LanguageModelResult> answer = new CompletableFuture<>();
        answers.add(answer);
        return answer;
    }, posted::add, main::get, clock::get, log::add);
    private final VillagerMindContext mara = resident("Mara", "north");
    private final VillagerMindContext ilse = resident("Ilse", "south");

    @Test
    void aVillageThatHasANameIsReadOnceAndNoModelIsAsked() {
        villages.names.put("north", "Pinewatch");

        names.want(mara);
        names.want(resident("Tom", "north"));

        assertEquals(1, villages.described, "a village found named is not looked at again");
        assertTrue(requests.isEmpty());
        assertTrue(log.isEmpty(), "and nothing is reported of it");
    }

    @Test
    void aVillageWithoutANameIsNamedOnceAndTheNameStoredWithItsOwner() {
        villages.names.put("south", "Dry Creek");

        names.want(mara);
        names.want(mara);

        assertEquals(1, requests.size(), "one request, however many turns ask while it is out");
        LanguageModelRequest request = requests.getFirst();
        assertEquals(LanguageModelRequest.Intent.VILLAGE_NAME, request.intent());
        assertEquals(mara.actorId(), request.actorId());
        assertTrue(request.context().contains("\"names_already_taken\":[\"Dry Creek\"]"));

        answers.getFirst().complete(LanguageModelResult.completed(request, "Pinewatch"));
        assertTrue(villages.names.get("north") == null, "nothing is stored off the server thread");
        drain();

        assertEquals("Pinewatch", villages.names.get("north"));
        assertEquals(List.of(line("written", "stored", "north", mara) + " name=Pinewatch"), log);
        clock.addAndGet(VillageNames.WRITE_INTERVAL_MILLIS);
        int described = villages.described;
        names.want(mara);
        assertEquals(described, villages.described, "a named village is left alone from then on");
        assertEquals(1, requests.size());
    }

    @Test
    void villagesAreNamedOneAtATimeAndNoFasterThanTheInterval() {
        names.want(mara);
        names.want(ilse);
        assertEquals(1, requests.size(), "one village is in the naming at a time");
        assertEquals(1, villages.described, "and no other is described meanwhile");

        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Pinewatch"));
        drain();
        names.want(ilse);
        assertEquals(1, requests.size(), "and the next starts no sooner than the interval");

        clock.addAndGet(VillageNames.WRITE_INTERVAL_MILLIS);
        names.want(ilse);
        assertEquals(2, requests.size());
        assertTrue(requests.get(1).context().contains("\"names_already_taken\":[\"Pinewatch\"]"),
                "the second village is told the first one's name");
    }

    @Test
    void aFailedRequestLeavesTheVillageAloneForAWhileThenItIsTriedAgain() {
        names.want(mara);
        answers.getFirst().complete(LanguageModelResult.unavailable(requests.getFirst(), "spend_server_day"));
        drain();

        assertEquals(List.of(line("failed", "spend_server_day", "north", mara)), log);
        clock.addAndGet(VillageNames.WRITE_INTERVAL_MILLIS);
        int described = villages.described;
        names.want(mara);
        assertEquals(described, villages.described, "left alone: not even described again");

        clock.addAndGet(VillageNames.RETRY_MILLIS);
        names.want(mara);
        assertEquals(2, requests.size());
    }

    @Test
    void aNameCodeRefusesOrThatCannotBeStoredIsNotKept() {
        villages.names.put("south", "Dry Creek");
        names.want(mara);
        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Dry Creek"));
        drain();
        assertTrue(villages.names.get("north") == null, "another village's name is no name for this one");
        assertEquals(List.of(line("failed", "name_refused", "north", mara)), log);

        clock.addAndGet(VillageNames.RETRY_MILLIS);
        villages.refuseStore = true;
        names.want(mara);
        answers.get(1).complete(LanguageModelResult.completed(requests.get(1), "Pinewatch"));
        drain();
        assertTrue(villages.names.get("north") == null);
        assertEquals(line("failed", "store_failed", "north", mara), log.getLast());

        clock.addAndGet(VillageNames.RETRY_MILLIS);
        villages.refuseStore = false;
        names.want(mara);
        port = Optional.empty();
        answers.get(2).complete(LanguageModelResult.completed(requests.get(2), "Pinewatch"));
        drain();
        assertEquals(line("failed", "store_failed", "north", mara), log.getLast(), "a lost owner stores nothing");
    }

    @Test
    void aVillageNamedMeanwhileKeepsThatNameAndNothingHappensOffTheServerThreadOrWhenSwitchedOff() {
        names.want(mara);
        villages.names.put("north", "Oldfield");
        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Pinewatch"));
        drain();
        assertEquals("Oldfield", villages.names.get("north"));
        assertEquals(List.of(line("kept", "already_named", "north", mara)), log);

        clock.addAndGet(VillageNames.WRITE_INTERVAL_MILLIS);
        int described = villages.described;
        main.set(false);
        names.want(ilse);
        main.set(true);
        port = Optional.empty();
        names.want(ilse);
        villages.unknown = true;
        port = Optional.of(villages);
        names.want(ilse);
        assertEquals(described + 1, villages.described, "only the owner that cannot describe it was asked");
        assertEquals(1, requests.size());

        VillageNames off = VillageNames.none();
        off.want(ilse);
        assertEquals(described + 1, villages.described);
    }

    @Test
    void aNameAnOperatorThrewAwayIsWrittenAfreshAndNeverTheSameAgain() {
        villages.names.put("north", "Pinewatch");
        names.want(mara);
        assertTrue(requests.isEmpty(), "a named village is left alone");

        villages.names.remove("north");
        names.forget("north", Optional.of("Pinewatch"));
        names.want(mara);

        assertEquals(1, requests.size(), "the village is named afresh at the next turn");
        assertTrue(requests.getFirst().context().contains("\"names_already_taken\":[\"Pinewatch\"]"),
                "and the model is told the name that was thrown away");
        answers.getFirst().complete(LanguageModelResult.completed(requests.getFirst(), "Pinewatch"));
        drain();
        assertTrue(villages.names.get("north") == null);
        assertEquals(line("failed", "name_refused", "north", mara), log.getLast(), "which code will not keep a second time");
    }

    @Test
    void namingIsOnUnlessAnOperatorSwitchesItOffAndAnythingButTrueOrFalseIsRefused() {
        MemoryConfiguration config = new MemoryConfiguration();
        assertTrue(VillageNameSettings.from(config).writeNames());
        config.set("villages.write-names", false);
        assertFalse(VillageNameSettings.from(config).writeNames());
        config.set("villages.write-names", "yes");
        assertThrows(IllegalArgumentException.class, () -> VillageNameSettings.from(config));
    }

    private void drain() {
        while (!posted.isEmpty()) {
            posted.removeFirst().run();
        }
    }

    private static String line(String outcome, String code, String village, VillagerMindContext resident) {
        return "Village name: outcome=" + outcome + " code=" + code + " village=" + village + " actor="
                + resident.actorId();
    }

    private VillagerMindContext resident(String name, String village) {
        VillagerMindContext resident = new VillagerMindContext(UUID.randomUUID(), UUID.randomUUID(), name, "farmer",
                "female", village, "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        villages.homes.put(resident.actorId(), village);
        return resident;
    }

    /** A village owner that knows each resident's village and keeps the names given. */
    private static final class Villages implements VillageNamePort {
        private final Map<UUID, String> homes = new HashMap<>();
        private final Map<String, String> names = new HashMap<>();
        private int described;
        private boolean unknown;
        private boolean refuseStore;

        @Override
        public Optional<Facts> describe(UUID actorId) {
            described++;
            String key = homes.get(actorId);
            if (unknown || key == null) {
                return Optional.empty();
            }
            return Optional.of(new Facts(key, Optional.ofNullable(names.get(key)), "minecraft:taiga", 20, 9,
                    Map.of("farmer", 3), Optional.of(6), true, false, false, true, Optional.empty(),
                    names.entrySet().stream().filter(entry -> !entry.getKey().equals(key)).map(Map.Entry::getValue)
                            .sorted().toList()));
        }

        @Override
        public Optional<String> store(String villageKey, String name) {
            if (refuseStore) {
                return Optional.empty();
            }
            return Optional.of(names.computeIfAbsent(villageKey, key -> name));
        }
    }
}
