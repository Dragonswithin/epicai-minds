package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of {@link ResidentStrangers}: only residents awake and free are asked about, at
 * most {@link ResidentStrangers#MOST_ASKED}; one that keeps a memory of the player, or whose read
 * fails, is no stranger; the replies come in the order given, after every read, through the
 * dispatch. Storage is a hand-made function; no Villagers or database runs.
 */
final class ResidentStrangersTest {
    private static final UUID PLAYER = new UUID(1, 1);

    @Test
    void residentsWithNoMemoryOfThePlayerAreListedNearestFirstAndAFailedReadIsNoStranger() {
        UUID knows = new UUID(2, 1);
        UUID broken = new UUID(2, 2);
        Set<UUID> asked = new java.util.HashSet<>();
        List<Runnable> later = new ArrayList<>();
        ResidentStrangers strangers = new ResidentStrangers((character, player) -> {
            asked.add(character);
            if (character.equals(broken)) {
                return CompletableFuture.failedFuture(new IllegalStateException("storage"));
            }
            return CompletableFuture.completedFuture(character.equals(knows));
        }, later::add);
        List<ResidentStrangers.Candidate> found = List.of(
                candidate(new UUID(3, 1), new UUID(2, 3), "Ivy", "mason", true),
                candidate(new UUID(3, 2), knows, "Gareth", "baker", true),
                candidate(new UUID(3, 3), new UUID(2, 4), "Asleep", "farmer", false),
                candidate(new UUID(3, 4), broken, "Tom", "guard", true),
                candidate(new UUID(3, 5), new UUID(2, 5), "Alba", "farmer", true));
        List<String> replies = new ArrayList<>();

        strangers.list(PLAYER, found, replies::add);
        assertEquals(List.of(), replies, "nothing is said until it is dispatched");
        later.forEach(Runnable::run);

        assertEquals(List.of("Stranger: Ivy role=mason entity=" + new UUID(3, 1),
                "Stranger: Alba role=farmer entity=" + new UUID(3, 5), "Strangers: 2 of 4"), replies);
        assertEquals(4, asked.size(), "a sleeping resident is not asked about");
    }

    private static ResidentStrangers.Candidate candidate(UUID entity, UUID character, String name, String role,
                                                         boolean awake) {
        return new ResidentStrangers.Candidate(entity, new VillagerMindContext(UUID.randomUUID(), character, name, role,
                "female", "v", "STANDARD", Optional.of(new VillagerMindContext.Activity("ACTIVE",
                true, awake ? "ACTIVE" : "SLEEPING", !awake, "IDLE", 1L, Optional.empty(), false)), ApiOutcome.SUCCESS, "ok", role, List.of(),
                VillagerMindContext.Wishlist.NOT_READ, Optional.empty(), ai.epic.minds.runtime.villagers.ResidentPolicyIntent.UNKNOWN));
    }
}
