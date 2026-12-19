package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.ConversationRecollection.Regard;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * A resident's lasting preferences for its free time, worked out in code from what it remembers and
 * from its nature, for Villagers to act on as it sees fit (roadmap item 22;
 * residents are to visit a friend, keep away from someone they dislike and do what they like in
 * their free time, each asked of Villagers, which may refuse).
 *
 * <p>This plugin never chooses a resident's moments: what a personality does outside a
 * conversation is Villagers', and nothing of it waits on a model. Relations are
 * data, like the dispositions {@code VillagerDispositionSync} hands over: whom it counts a friend,
 * whom it would rather keep away from, and what it likes to do. They are read from the one-word
 * regard the memory requests already return beside an opinion
 * ({@link ConversationRecollection#REGARD} for a player, {@link ConversationRecollection#RESIDENT_REGARD}
 * for another resident), the newest for each counterpart standing ({@link #standing}); no request
 * is made for them. A blow its body remembers from someone (Core's journal, through ingestion)
 * newer than that regard makes it no better than disliked, with no model in it.
 * Friends are residents only, at most {@link #MOST_FRIENDS}, the most recently regarded first;
 * anyone regarded as disliked or an enemy is avoided, at most {@link #MOST_AVOIDED} of each kind.
 * Players are named by their UUID alone and no name is kept. Pastimes come from the subjects the
 * character likes ({@link PersonaTraits#favouriteTopics}) and its sociability, at most
 * {@link #MOST_PASTIMES}, never none. Pure and immutable.
 *
 * <p>Its standing toward people (Villagers API 3.8) is handed over with them: the residents and
 * players it likes (a regard of friend or liked) and those it avoids (disliked or enemy), at most
 * {@link #MOST_AVOIDED} of each; its friends are the first few of the residents it likes. What
 * Villagers does with standing is its own; whether standing may change a price is the maintainer's and off.
 *
 * @param friends character ids of residents it regards as a friend or likes, newest regard first
 * @param likedResidents character ids of every resident it regards as a friend or likes, newest first
 * @param avoidedResidents character ids of residents it dislikes or counts an enemy
 * @param likedPlayers UUIDs of players it regards as a friend or likes
 * @param avoidedPlayers UUIDs of players it dislikes or counts an enemy
 * @param pastimes what it likes to do in free time, the likeliest first
 */
public record ResidentRelations(List<UUID> friends, List<UUID> likedResidents, List<UUID> avoidedResidents,
                                List<UUID> likedPlayers, List<UUID> avoidedPlayers, List<Pastime> pastimes) {
    /** Most friends handed over. */
    public static final int MOST_FRIENDS = 3;
    /** Most residents, and most players, it is said to avoid. */
    public static final int MOST_AVOIDED = 8;
    /** Most pastimes. */
    public static final int MOST_PASTIMES = 2;

    /** What a resident may like to do in its free time; Villagers decides whether and when. */
    public enum Pastime {
        FISHING, GARDENING, WALKING_OUT, SITTING_BY_WATER, VISITING_NEIGHBOURS
    }

    public ResidentRelations {
        friends = List.copyOf(friends);
        likedResidents = List.copyOf(likedResidents);
        avoidedResidents = List.copyOf(avoidedResidents);
        likedPlayers = List.copyOf(likedPlayers);
        avoidedPlayers = List.copyOf(avoidedPlayers);
        pastimes = List.copyOf(pastimes);
        if (friends.size() > MOST_FRIENDS || likedResidents.size() > MOST_AVOIDED
                || avoidedResidents.size() > MOST_AVOIDED || likedPlayers.size() > MOST_AVOIDED
                || avoidedPlayers.size() > MOST_AVOIDED || pastimes.isEmpty() || pastimes.size() > MOST_PASTIMES
                || !likedResidents.containsAll(friends) || likedResidents.stream().anyMatch(avoidedResidents::contains)
                || likedPlayers.stream().anyMatch(avoidedPlayers::contains)) {
            throw new IllegalArgumentException("Relations are bounded, have a pastime, and like nobody they avoid.");
        }
    }

    /**
     * The relations of a character.
     *
     * @param recalled the character's memories as storage returned them, newest first
     * @param nature the character's drawn nature
     */
    public static ResidentRelations of(List<ActorMemoryEntry> recalled, PersonaTraits nature) {
        Objects.requireNonNull(recalled, "recalled");
        Objects.requireNonNull(nature, "nature");
        Set<UUID> seen = new HashSet<>();
        List<UUID> friends = new ArrayList<>();
        List<UUID> likedResidents = new ArrayList<>();
        List<UUID> likedPlayers = new ArrayList<>();
        List<UUID> avoidedResidents = new ArrayList<>();
        List<UUID> avoidedPlayers = new ArrayList<>();
        for (ActorMemoryEntry memory : recalled) {
            Optional<String> topic = memory.topic();
            boolean resident = topic.filter(ConversationRecollection.RESIDENT_REGARD::equals).isPresent();
            boolean player = topic.filter(ConversationRecollection.REGARD::equals).isPresent() || blow(memory);
            if ((!resident && !player) || memory.counterpart().isEmpty() || !seen.add(memory.counterpart().orElseThrow())) {
                continue; // Not a regard or a blow, or someone already weighed.
            }
            UUID whom = memory.counterpart().orElseThrow();
            Optional<Regard> regard = standing(recalled, whom, resident);
            if (regard.isEmpty()) {
                continue;
            }
            switch (regard.orElseThrow()) {
                case FRIEND, LIKED -> {
                    List<UUID> liked = resident ? likedResidents : likedPlayers;
                    if (liked.size() < MOST_AVOIDED) {
                        liked.add(whom);
                        if (resident && friends.size() < MOST_FRIENDS) {
                            friends.add(whom);
                        }
                    }
                }
                case DISLIKED, ENEMY -> {
                    List<UUID> avoided = resident ? avoidedResidents : avoidedPlayers;
                    if (avoided.size() < MOST_AVOIDED) {
                        avoided.add(whom);
                    }
                }
                case NEUTRAL -> {
                    // Neither sought out nor kept away from.
                }
            }
        }
        return new ResidentRelations(friends, likedResidents, avoidedResidents, likedPlayers, avoidedPlayers,
                pastimes(nature));
    }

    /**
     * Where somebody stands with the character now: the newest regard of them, made no better than
     * disliked by any blow from them its body remembers after that conversation. Occurrence times,
     * not asynchronous SQL arrival, order these facts; a blow with no regard yet is disliked.
     *
     * @param resident true for another resident, whose regard is kept under its own topic
     */
    public static Optional<Regard> standing(List<ActorMemoryEntry> recalled, UUID whom, boolean resident) {
        String topic = resident ? ConversationRecollection.RESIDENT_REGARD : ConversationRecollection.REGARD;
        Optional<ActorMemoryEntry> newest = recalled.stream().filter(memory -> memory.topic().filter(topic::equals)
                .isPresent() && memory.counterpart().filter(whom::equals).isPresent()
                && Regard.of(memory.summary()).isPresent()).findFirst();
        Optional<Regard> regard = newest.flatMap(memory -> Regard.of(memory.summary()));
        boolean struckSince = recalled.stream().anyMatch(memory -> blow(memory)
                && memory.counterpart().filter(whom::equals).isPresent()
                && newest.filter(said -> !memory.source().occurredAt().isAfter(said.source().occurredAt())).isEmpty());
        return struckSince ? Optional.of(regard.orElse(Regard.NEUTRAL).worse(Regard.DISLIKED)) : regard;
    }

    /** Whether a memory is a blow its body took from someone, as ingestion stores one. */
    private static boolean blow(ActorMemoryEntry memory) {
        return memory.source().kind() == ActorMemorySource.Kind.OBSERVED_EVENT
                && memory.topic().filter(CoreEventMemoryPolicy.ATTACK_TOPIC::equals).isPresent()
                && WitnessedDeed.livedThrough(memory);
    }

    /** What it likes to do: visiting first for a sociable one, then by the subjects it likes. */
    static List<Pastime> pastimes(PersonaTraits nature) {
        Set<Pastime> chosen = new LinkedHashSet<>();
        if (nature.sociability() == PersonaTraits.Level.HIGH || nature.sociability() == PersonaTraits.Level.VERY_HIGH) {
            chosen.add(Pastime.VISITING_NEIGHBOURS);
        }
        for (String topic : nature.favouriteTopics()) {
            pastime(topic).ifPresent(chosen::add);
        }
        if (chosen.isEmpty()) {
            chosen.add(Pastime.WALKING_OUT);
        }
        return chosen.stream().limit(MOST_PASTIMES).toList();
    }

    private static Optional<Pastime> pastime(String topic) {
        return Optional.ofNullable(switch (topic) {
            case "food", "animals" -> Pastime.FISHING;
            case "building", "work", "trade" -> Pastime.GARDENING;
            case "travel", "places", "weather" -> Pastime.WALKING_OUT;
            case "tales", "past" -> Pastime.SITTING_BY_WATER;
            case "people" -> Pastime.VISITING_NEIGHBOURS;
            default -> null;
        });
    }
}
