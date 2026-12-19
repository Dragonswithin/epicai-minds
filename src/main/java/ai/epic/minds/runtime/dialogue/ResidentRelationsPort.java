package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Hands a resident's relations to the owner of resident behavior (roadmap item 22, part C).
 *
 * <p>What a personality does outside a conversation is Villagers': this plugin
 * works out, in code, whom a resident counts a friend and what it likes to do in its free time
 * ({@link ResidentRelations}), and whom it likes and avoids ({@link Standing}), and the implementer, {@code VillagerRelationsSync}, stores that on
 * the resident through Villagers' relations service, which applies it in its own free-time policy
 * with no call back here. This Minds-owned interface holds no Villagers type, so the plugin can ask
 * for it whether or not Villagers is installed. Server thread only.
 */
public interface ResidentRelationsPort {
    /** The character ids of the residents the behavior owner holds now; empty when it can say nothing. */
    List<UUID> residents();

    /** Actual recorded-at of this current incarnation; absence defeats coverage. Server thread. */
    Optional<Instant> createdAt(UUID characterId);

    /** Immediately withdraws only the caller publication coverage, preserving all relation fields. */
    String unknownMeetings(UUID characterId);

    /**
     * Who a resident likes and avoids: residents by character id, players by UUID, at most eight of
     * each, nobody both. Its effect on prices is the maintainer's to decide and off.
     */
    record Standing(List<UUID> likedResidents, List<UUID> dislikedResidents, List<UUID> likedPlayers,
                    List<UUID> dislikedPlayers) {
        /** Nobody liked or disliked. */
        public static final Standing NONE = new Standing(List.of(), List.of(), List.of(), List.of());

        public Standing {
            likedResidents = List.copyOf(likedResidents);
            dislikedResidents = List.copyOf(dislikedResidents);
            likedPlayers = List.copyOf(likedPlayers);
            dislikedPlayers = List.copyOf(dislikedPlayers);
        }
    }

    /**
     * Replaces one character's friends, pastimes and standing.
     *
     * @param friends other residents' character ids, at most {@link ResidentRelations#MOST_FRIENDS}
     * @param pastimes one or two, the likeliest first
     * @param standing whom it likes and avoids (Villagers API 3.8)
     * @return {@link #SET} when stored, else the owner's bounded refusal code, such as
     *     {@code friend_not_found}
     */
    String hand(UUID characterId, List<UUID> friends, List<ResidentRelations.Pastime> pastimes, Standing standing, Optional<Set<UUID>> metPlayers);

    /** What {@link #hand} returns when the relations were stored. */
    String SET = "set";
}
