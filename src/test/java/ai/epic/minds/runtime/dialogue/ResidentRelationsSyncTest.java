package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ResidentRelationsSync}: a pass hands each resident's friends and
 * pastimes over once, and again only when they change; a friend off the roster is never named;
 * a friend refusal is tried once more with no friends; a pass goes round the roster in turn, never
 * overlaps another, and logs only when something was written, refused or failed. The port and the
 * memory store are hand-made; the dispatcher runs at once.
 */
final class ResidentRelationsSyncTest {
    private static final Instant NOON = Instant.parse("2026-11-15T12:00:00Z");
    private final List<UUID> roster = new ArrayList<>();
    private final Map<UUID, List<ActorMemoryEntry>> memories = new HashMap<>();
    private final List<String> handed = new ArrayList<>();
    private final Map<UUID, ResidentRelationsPort.Standing> standings = new java.util.HashMap<>();
    private final List<String> log = new ArrayList<>();
    private String refuseWithFriends;
    private final List<CompletableFuture<List<ActorMemoryEntry>>> held = new ArrayList<>();
    private boolean holdRecalls;
    private int next;
    private final ResidentRelationsPort port = new ResidentRelationsPort() {
        @Override
        public List<UUID> residents() {
            return List.copyOf(roster);
        }

        @Override
        public Optional<Instant> createdAt(UUID character) { return Optional.of(NOON); }

        @Override
        public String unknownMeetings(UUID character) { return SET; }

        @Override
        public String hand(UUID characterId, List<UUID> friends, List<ResidentRelations.Pastime> pastimes,
                           Standing standing, Optional<Set<UUID>> players) {
            if (refuseWithFriends != null && !(friends.isEmpty() && standing.likedResidents().isEmpty()
                    && standing.dislikedResidents().isEmpty())) {
                return refuseWithFriends;
            }
            handed.add(characterId + " " + friends + " " + pastimes);
            standings.put(characterId, standing);
            return SET;
        }
    };
    private final ResidentRelationsSync sync = new ResidentRelationsSync(() -> Optional.of(port), character -> {
        if (holdRecalls) {
            CompletableFuture<List<ActorMemoryEntry>> later = new CompletableFuture<>();
            held.add(later);
            return later;
        }
        return CompletableFuture.completedFuture(memories.getOrDefault(character, List.of()));
    }, (character, created) -> CompletableFuture.completedFuture(Optional.empty()), Runnable::run, log::add);

    @Test
    void aResidentsRelationsAreHandedOverOnceAndAgainOnlyWhenTheyChange() {
        UUID mara = new UUID(1, 1);
        UUID tom = new UUID(1, 2);
        UUID stranger = new UUID(1, 3);
        roster.addAll(List.of(mara, tom));
        memories.put(mara, List.of(regard(mara, tom, "friend"), regard(mara, stranger, "liked")));

        sync.sync();
        assertEquals(2, handed.size());
        assertTrue(handed.getFirst().startsWith(mara + " [" + tom + "] "), handed.getFirst());
        assertEquals(List.of(tom), standings.get(mara).likedResidents(),
                "a resident off the roster is handed over in no standing");
        assertTrue(log.stream().anyMatch(line -> line.startsWith("Resident relations set: character=" + mara
                + " friends=1 liked=1 disliked=0 pastimes=")), log.toString());
        assertTrue(log.getLast().startsWith("Resident relations: written=2 unchanged=0 refused=0 failed=0"), log.getLast());

        log.clear();
        sync.sync();
        assertEquals(2, handed.size(), "nothing changed, so nothing is handed over again");
        assertEquals(List.of(), log, "a pass that changed nothing says nothing");

        memories.put(mara, List.of(regard(mara, tom, "enemy")));
        sync.sync();
        assertEquals(3, handed.size());
        assertTrue(handed.getLast().startsWith(mara + " [] "), handed.getLast());
        assertEquals(List.of(tom), standings.get(mara).dislikedResidents());
    }

    @Test
    void aStandingRefusalIsTriedOnceMoreNamingNoResidentSoPlayersStillGo() {
        UUID mara = new UUID(4, 1);
        UUID tom = new UUID(4, 2);
        UUID garrick = new UUID(4, 3);
        roster.addAll(List.of(mara, tom));
        memories.put(mara, List.of(regard(mara, tom, "enemy"), new ActorMemoryEntry(new UUID(9, 9), mara,
                new ActorMemorySource(new UUID(8, next++), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON),
                "liked", NOON, Optional.of(garrick), Optional.of(ConversationRecollection.REGARD), false, java.util.Optional.empty())));
        refuseWithFriends = "standing_is_self";

        sync.sync();
        assertEquals(new ResidentRelationsPort.Standing(List.of(), List.of(), List.of(garrick), List.of()),
                standings.get(mara));
        assertTrue(log.getLast().contains("codes=standing_is_self"), log.getLast());
    }

    @Test
    void aFriendRefusalIsTriedOnceMoreWithNoFriendsSoThePastimesStillGo() {
        UUID mara = new UUID(2, 1);
        UUID tom = new UUID(2, 2);
        roster.addAll(List.of(mara, tom));
        memories.put(mara, List.of(regard(mara, tom, "friend")));
        refuseWithFriends = "friend_not_found";

        sync.sync();
        assertTrue(handed.contains(mara + " [] " + ResidentRelations.pastimes(PersonaTraits.of(mara))), handed.toString());
        assertTrue(log.getLast().contains("codes=friend_not_found"), log.getLast());
    }

    @Test
    void aPassGoesRoundTheRosterInTurnAndNeverOverlapsAnother() {
        for (int index = 0; index < ResidentRelationsSync.PER_PASS + 3; index++) {
            roster.add(new UUID(3, index));
        }
        holdRecalls = true;
        sync.sync();
        sync.sync();
        assertEquals(ResidentRelationsSync.PER_PASS, held.size(), "a pass still running is not overlapped");
        held.forEach(read -> read.complete(List.of()));
        held.clear();
        sync.sync();
        assertEquals(ResidentRelationsSync.PER_PASS, held.size());
        held.forEach(read -> read.complete(List.of()));
        assertTrue(handed.stream().anyMatch(line -> line.startsWith(new UUID(3, ResidentRelationsSync.PER_PASS)
                .toString())), "the next pass starts where the last stopped");
    }

    private ActorMemoryEntry regard(UUID character, UUID whom, String word) {
        return new ActorMemoryEntry(new UUID(9, 9), character, new ActorMemorySource(new UUID(8, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), word, NOON, Optional.of(whom),
                Optional.of(ConversationRecollection.RESIDENT_REGARD), false, java.util.Optional.empty());
    }
}
