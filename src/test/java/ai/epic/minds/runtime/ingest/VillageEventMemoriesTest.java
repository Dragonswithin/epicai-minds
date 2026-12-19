package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link VillageEventMemories}: each witness of a death, a replacement or an alarm keeps one
 * line in its own words, with no player and no topic, as an observed event; the one who died keeps
 * nothing and the newcomer remembers coming in its predecessor's place; a death's cause is worded
 * from Core's damage type, or not at all; a kill is the killer's own deed and its neighbours' news,
 * one memory an hour for each killer and creature; the same happening told twice has the same
 * source; and a happening with no witness logs nothing. No storage, Villagers or model runs.
 */
final class VillageEventMemoriesTest {
    private static final Instant NIGHT = Instant.parse("2026-11-14T03:00:00Z");
    private static final VillageLifePort.Witness ADA = new VillageLifePort.Witness(new UUID(1, 1), new UUID(2, 1));
    private static final VillageLifePort.Witness BRAM = new VillageLifePort.Witness(new UUID(1, 2), new UUID(2, 2));
    private final Memory memory = new Memory();
    private final List<String> log = new ArrayList<>();
    private final VillageEventMemories memories = new VillageEventMemories(memory, log::add);

    @Test
    void aDeathIsRememberedByItsNeighboursWithHowItHappened() {
        memories.happened(happening("died/1", VillageLifePort.Kind.DIED, Optional.of(new UUID(2, 9)),
                Optional.of("Gareth"), Optional.empty(), Optional.of("mob_attack"), false, List.of(ADA, BRAM)));

        assertEquals(List.of("Gareth died, killed by a monster.|" + ADA.characterId(),
                "Gareth died, killed by a monster.|" + BRAM.characterId()), memory.lines);
        assertEquals(ActorMemorySource.Kind.OBSERVED_EVENT, memory.sources.getFirst().kind());
        assertEquals(NIGHT, memory.sources.getFirst().occurredAt());
        assertEquals(List.of("Village event memories: kind=died witnesses=2 village=v1"), log);
        assertEquals("and nobody saw how", VillageEventMemories.how(Optional.of("minecraft:something_new")));
        assertEquals("drowned", VillageEventMemories.how(Optional.of("minecraft:drown")));
    }

    @Test
    void aNewcomerRemembersWhoseplaceItTookAndTheOthersRememberItCame() {
        VillageLifePort.Witness iris = new VillageLifePort.Witness(new UUID(1, 3), new UUID(2, 3));
        memories.happened(happening("replaced/2", VillageLifePort.Kind.REPLACED, Optional.of(iris.characterId()),
                Optional.of("Iris"), Optional.of("Gareth"), Optional.empty(), false, List.of(ADA, iris)));

        assertEquals(List.of("Iris came to live here in the place of Gareth.|" + ADA.characterId(),
                "I came to live here in the place of Gareth, who died.|" + iris.characterId()), memory.lines);
    }

    @Test
    void anAlarmIsRememberedAsARaidOrMonstersAndItsEnd() {
        memories.happened(happening("alarm_raised/3", VillageLifePort.Kind.ALARM_RAISED, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), true, List.of(ADA)));
        memories.happened(happening("alarm_raised/4", VillageLifePort.Kind.ALARM_RAISED, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, List.of(ADA)));
        memories.happened(happening("alarm_ended/5", VillageLifePort.Kind.ALARM_ENDED, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, List.of(ADA)));
        memories.happened(happening("alarm_ended/6", VillageLifePort.Kind.ALARM_ENDED, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), false, List.of()));

        assertEquals(List.of("Raiders attacked the village, and the alarm was raised.|" + ADA.characterId(),
                "Monsters got into the village, and the alarm was raised.|" + ADA.characterId(),
                "The alarm in the village ended, and it was safe again.|" + ADA.characterId()), memory.lines);
        assertEquals(3, log.size(), "a happening nobody witnessed logs nothing");
    }

    @Test
    void aNeighbourGoingHungryAndEatingAgainIsRememberedByTheOthers() {
        UUID gareth = new UUID(2, 9);
        memories.happened(happening("starving/9", VillageLifePort.Kind.STARVING, Optional.of(gareth),
                Optional.of("Gareth"), Optional.empty(), Optional.empty(), false,
                List.of(ADA, new VillageLifePort.Witness(new UUID(1, 9), gareth))));
        memories.happened(happening("fed/10", VillageLifePort.Kind.FED, Optional.of(gareth), Optional.of("Gareth"),
                Optional.empty(), Optional.empty(), false, List.of(ADA)));

        assertEquals(List.of("Gareth is starving, with no food, and has left work to find some.|" + ADA.characterId(),
                "Gareth has eaten again after going hungry.|" + ADA.characterId()), memory.lines,
                "its own hunger is its body's, not a memory here");
    }

    @Test
    void aKillIsTheKillersOwnDeedAndItsNeighboursNewsKeptOnceAnHourForEachKillerAndCreature() {
        memories.happened(happening("hostile_killed/11", VillageLifePort.Kind.HOSTILE_KILLED,
                Optional.of(BRAM.characterId()), Optional.of("Bram"), Optional.empty(), Optional.of("minecraft:zombie"),
                false, List.of(ADA, BRAM)));
        assertEquals(List.of("Bram killed a zombie that came at the village.|" + ADA.characterId(),
                "I killed a zombie that came at the village.|" + BRAM.characterId()), memory.lines);
        assertEquals(List.of("Village event memories: kind=hostile_killed witnesses=2 village=v1"), log);
        assertEquals("an enderman", VillageEventMemories.creature("minecraft:enderman"));

        memories.happened(new VillageLifePort.Happening("hostile_killed/12", VillageLifePort.Kind.HOSTILE_KILLED, "v1",
                Optional.of(BRAM.characterId()), Optional.of("Bram"), Optional.empty(), Optional.of("minecraft:zombie"),
                false, NIGHT.plusSeconds(600), List.of(ADA)));
        assertEquals(memory.sources.get(0).sourceId(), memory.sources.get(2).sourceId(),
                "a second zombie by the same hand within the hour is the same memory");
        memories.happened(new VillageLifePort.Happening("hostile_killed/13", VillageLifePort.Kind.HOSTILE_KILLED, "v1",
                Optional.of(BRAM.characterId()), Optional.of("Bram"), Optional.empty(), Optional.of("minecraft:skeleton"),
                false, NIGHT.plusSeconds(600), List.of(ADA)));
        assertNotEquals(memory.sources.get(0).sourceId(), memory.sources.get(3).sourceId(), "another creature is another");
        assertThrows(IllegalArgumentException.class, () -> happening("hostile_killed/14",
                VillageLifePort.Kind.HOSTILE_KILLED, Optional.of(BRAM.characterId()), Optional.of("Bram"),
                Optional.empty(), Optional.empty(), false, List.of()));
    }

    @Test
    void theSameHappeningHasTheSameSourceAndADeathMustNameWhom() {
        VillageLifePort.Happening died = happening("died/7", VillageLifePort.Kind.DIED, Optional.empty(),
                Optional.of("Gareth"), Optional.empty(), Optional.empty(), false, List.of(ADA, BRAM));
        memories.happened(died);
        memories.happened(died);
        assertEquals(memory.sources.get(0).sourceId(), memory.sources.get(2).sourceId());
        assertNotEquals(memory.sources.get(0).sourceId(), memory.sources.get(1).sourceId(), "each witness its own");
        assertThrows(IllegalArgumentException.class, () -> happening("died/8", VillageLifePort.Kind.DIED,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false, List.of()));
    }

    private static VillageLifePort.Happening happening(String id, VillageLifePort.Kind kind, Optional<UUID> subject,
                                                       Optional<String> name, Optional<String> predecessor,
                                                       Optional<String> cause, boolean raid,
                                                       List<VillageLifePort.Witness> witnesses) {
        return new VillageLifePort.Happening(id, kind, "v1", subject, name, predecessor, cause, raid, NIGHT, witnesses);
    }

    private static final class Memory implements ObservedMemoryPort {
        final List<String> lines = new ArrayList<>();
        final List<ActorMemorySource> sources = new ArrayList<>();

        @Override
        public CompletableFuture<MemoryWriteResult> rememberObserved(UUID actorId, UUID characterId,
                ActorMemorySource source, String summary, Optional<UUID> aboutPlayer, Optional<String> topic) {
            if (aboutPlayer.isPresent() || topic.isPresent()) {
                throw new AssertionError("village life names no player and has no topic");
            }
            lines.add(summary + "|" + characterId);
            sources.add(source);
            return CompletableFuture.completedFuture(MemoryWriteResult.ACCEPTED);
        }

        @Override
        public CompletableFuture<MemoryWriteResult> rememberDeal(ai.epic.minds.memory.PlayerDealRecord deal) {
            var fact = deal.asMemory();
            return rememberObserved(deal.actorId(), deal.memoryIdentity(), fact.source(), fact.summary(),
                    fact.counterpart(), fact.topic());
        }

        @Override
        public CompletableFuture<Optional<IngestionCursor>> loadCursor(String consumerId) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<Void> saveCursor(String consumerId, IngestionCursor cursor) {
            return CompletableFuture.completedFuture(null);
        }
    }
}
