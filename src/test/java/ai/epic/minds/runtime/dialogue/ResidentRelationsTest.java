package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.dialogue.ResidentRelations.Pastime;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ResidentRelations}: friends and the avoided are read from the newest
 * one-word regard of each counterpart, residents and players apart and within their bounds, and
 * pastimes from the nature, never none. Hand-made memories; no model or store takes part.
 */
final class ResidentRelationsTest {
    private static final UUID ACTOR = new UUID(1, 1);
    private static final UUID CHARACTER = new UUID(1, 2);
    private static final Instant NOON = Instant.parse("2026-11-14T12:00:00Z");
    private int next;

    @Test
    void theNewestRegardOfEachStandsAndResidentsAndPlayersAreKeptApart() {
        UUID hilda = new UUID(2, 1);
        UUID orrin = new UUID(2, 2);
        UUID tom = new UUID(2, 3);
        UUID garrick = new UUID(3, 1);
        UUID pell = new UUID(3, 2);
        List<ActorMemoryEntry> recalled = List.of(
                regard(hilda, "friend", true),
                regard(orrin, "enemy", true),
                regard(garrick, "disliked", false),
                regard(pell, "liked", false),
                regard(tom, "neutral", true),
                regard(orrin, "friend", true),
                regard(hilda, "enemy", true),
                opinion(tom, "Tom is a fine fellow."));

        ResidentRelations relations = ResidentRelations.of(recalled, nature(Level.MIDDLE, List.of()));
        assertEquals(List.of(hilda), relations.friends(), "a player liked is no friend to visit, and Tom is neutral");
        assertEquals(List.of(orrin), relations.avoidedResidents(), "Orrin's newer regard stands");
        assertEquals(List.of(garrick), relations.avoidedPlayers());
        assertEquals(List.of(hilda), relations.likedResidents());
        assertEquals(List.of(pell), relations.likedPlayers(), "a player liked is standing, not a friend");
    }

    @Test
    void aBlowSinceTheLastRegardMakesSomebodyNoBetterThanDisliked() {
        UUID garrick = new UUID(3, 1);
        UUID pell = new UUID(3, 2);
        ActorMemoryEntry liked = regard(garrick, "liked", false);
        ActorMemoryEntry struck = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON.plusSeconds(60)), "A player attacked me.", NOON.plusSeconds(60),
                Optional.of(garrick), Optional.of(ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy.ATTACK_TOPIC), false, java.util.Optional.empty());
        assertEquals(Optional.of(ConversationRecollection.Regard.DISLIKED),
                ResidentRelations.standing(List.of(struck, liked), garrick, false));
        ActorMemoryEntry enemy = regard(pell, "enemy", false);
        ActorMemoryEntry struckByPell = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON.plusSeconds(60)), "A player attacked me.", NOON.plusSeconds(60),
                Optional.of(pell), Optional.of(ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy.ATTACK_TOPIC), false, java.util.Optional.empty());
        assertEquals(Optional.of(ConversationRecollection.Regard.ENEMY),
                ResidentRelations.standing(List.of(struckByPell, enemy), pell, false), "a blow never makes it better");
        assertEquals(List.of(garrick, pell), ResidentRelations.of(List.of(struck, liked, struckByPell, enemy),
                nature(Level.MIDDLE, List.of())).avoidedPlayers());
        ActorMemoryEntry earlierBlow = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON.minusSeconds(60)), "A player attacked me.",
                NOON.minusSeconds(60), Optional.of(garrick),
                Optional.of(ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy.ATTACK_TOPIC), false, java.util.Optional.empty());
        assertEquals(Optional.of(ConversationRecollection.Regard.LIKED),
                ResidentRelations.standing(List.of(liked, earlierBlow), garrick, false),
                "a regard newer than the blow stands");
        assertEquals(ConversationRecollection.Regard.LIKED, ConversationRecollection.Regard.NEUTRAL
                .toward(ConversationRecollection.Regard.FRIEND));
        assertEquals(ConversationRecollection.Regard.NEUTRAL, ConversationRecollection.Regard.NEUTRAL
                .toward(ConversationRecollection.Regard.NEUTRAL));
    }

    @Test
    void friendsAndTheAvoidedAreBoundedAndAPastimeIsNeverMissing() {
        List<ActorMemoryEntry> recalled = new java.util.ArrayList<>();
        for (int index = 0; index < 12; index++) {
            recalled.add(regard(new UUID(4, index), "liked", true));
            recalled.add(regard(new UUID(5, index), "enemy", false));
        }
        ResidentRelations relations = ResidentRelations.of(recalled, nature(Level.MIDDLE, List.of()));
        assertEquals(ResidentRelations.MOST_FRIENDS, relations.friends().size());
        assertEquals(new UUID(4, 0), relations.friends().getFirst());
        assertEquals(ResidentRelations.MOST_AVOIDED, relations.avoidedPlayers().size());
        assertEquals(ResidentRelations.MOST_AVOIDED, relations.likedResidents().size());
        assertEquals(relations.friends(), relations.likedResidents().subList(0, ResidentRelations.MOST_FRIENDS),
                "the friends are the first of those it likes");
        assertEquals(List.of(Pastime.WALKING_OUT), relations.pastimes());
        assertThrows(IllegalArgumentException.class, () -> new ResidentRelations(List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of()));
        UUID both = new UUID(6, 1);
        assertThrows(IllegalArgumentException.class, () -> new ResidentRelations(List.of(), List.of(), List.of(),
                List.of(both), List.of(both), List.of(Pastime.FISHING)), "nobody is liked and avoided");
        assertThrows(IllegalArgumentException.class, () -> new ResidentRelations(List.of(both), List.of(), List.of(),
                List.of(), List.of(), List.of(Pastime.FISHING)), "a friend is one it likes");
    }

    @Test
    void pastimesFollowTheNature() {
        assertEquals(List.of(Pastime.VISITING_NEIGHBOURS, Pastime.FISHING),
                ResidentRelations.pastimes(nature(Level.VERY_HIGH, List.of("food", "tales", "travel"))));
        assertEquals(List.of(Pastime.SITTING_BY_WATER, Pastime.GARDENING),
                ResidentRelations.pastimes(nature(Level.LOW, List.of("tales", "work"))));
    }

    private static PersonaTraits nature(Level sociability, List<String> topics) {
        Map<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.MIDDLE);
        }
        levels.put(Trait.SOCIABILITY, sociability);
        Map<String, String> subjects = Map.of("food", "food and cooking", "tales", "the old tales", "travel",
                "who comes and goes", "work", "your own trade");
        return new PersonaTraits(levels, "wry", topics.stream().map(subjects::get).toList());
    }

    private ActorMemoryEntry regard(UUID whom, String word, boolean resident) {
        return stored(whom, word, resident ? ConversationRecollection.RESIDENT_REGARD : ConversationRecollection.REGARD);
    }

    private ActorMemoryEntry opinion(UUID whom, String text) {
        return stored(whom, text, ConversationRecollection.OPINION);
    }

    private ActorMemoryEntry stored(UUID whom, String text, String topic) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(whom),
                Optional.of(topic), false, java.util.Optional.empty());
    }
}
