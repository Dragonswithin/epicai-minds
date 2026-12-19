package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks the mood recent events leave a resident in: each kind of event and which is the more
 * pressing, how long each lasts, and that conversation memories, another character's memories and
 * a present the resident gave away leave none. Hand-written memories in the stored form of
 * {@code CoreEventMemoryPolicy} and {@code ExchangeMemoryPolicy} lines; no storage, model or clock.
 */
final class LingeringMoodTest {
    private static final UUID CHARACTER = UUID.fromString("00000000-0000-4000-8000-00000000c001");
    private static final UUID PLAYER = UUID.fromString("00000000-0000-4000-8000-00000000b001");
    private static final Instant NOW = Instant.parse("2026-11-13T12:00:00Z");

    @Test
    void musicTasteCanLingerWithoutPlayerIdentityAndDangerStillWins() {
        var liked = event("I heard music.", 2, Optional.empty(), Optional.of("music_liked"));
        var disliked = event("A player played loud music.", 1, Optional.of(PLAYER), Optional.of("music_disliked"));
        assertEquals(Optional.of("in good spirits after hearing music you enjoyed earlier"), mood(liked));
        assertEquals(Optional.of("a little irritated after loud music you disliked earlier"), mood(liked, disliked));
        assertEquals(Optional.of("a little irritated after loud music you disliked earlier"), mood(disliked, liked));
        assertEquals(Optional.empty(), ResidentRelations.standing(List.of(disliked), PLAYER, false),
                "an opinion of music is not a player standing or price input");
        assertEquals(Optional.of("still shaken from being hurt not long ago"),
                mood(disliked, event("A player attacked me.", 1, Optional.of(PLAYER), Optional.of("danger"))));
        assertEquals(Optional.empty(), mood(event("A player played loud music.", 11, Optional.of(PLAYER),
                Optional.of("music_disliked"))));
        assertEquals(Optional.empty(), mood(event("I enjoyed that kind of music.", 1)),
                "free song/library text cannot manufacture the typed observation");
        var talk = new ActorMemoryEntry(UUID.randomUUID(), CHARACTER,
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOW),
                "I heard music.", NOW, Optional.of(PLAYER), Optional.of("music_liked"), false, java.util.Optional.empty());
        assertEquals(Optional.empty(), mood(talk));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"),
                mood(disliked, event("A player gave me 3 bread.", 0, Optional.of(PLAYER), Optional.of("trade"))));
    }

    @Test
    void eachRecentEventLeavesItsOwnMoodAndTheMostPressingWins() {
        ActorMemoryEntry blow = event("A player attacked me.", 5, Optional.of(PLAYER), Optional.of("danger"));
        ActorMemoryEntry flight = event("I had to run from a threat.", 5);
        ActorMemoryEntry seenOff = event("I drove off a threat while on guard.", 5);
        ActorMemoryEntry sale = event("Mara bought 6 bread from me for 2 emerald.", 5);

        assertEquals(Optional.of("still shaken from being hurt not long ago"), mood(sale, seenOff, flight, blow));
        assertEquals(Optional.of("still shaken from being hurt not long ago"),
                mood(event("Something hurt me and woke me in my bed.", 15)));
        assertEquals(Optional.of("still shaken from being hurt not long ago"),
                mood(event("I nearly drowned but got back to air.", 1)));
        assertEquals(Optional.of("still jumpy after a fright earlier"), mood(sale, seenOff, flight));
        assertEquals(Optional.of("still jumpy after a fright earlier"), mood(event("I had to fall back from a fight.", 2)));
        assertEquals(Optional.of("pleased with yourself for seeing off a threat earlier"), mood(sale, seenOff));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"), mood(sale));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"),
                mood(event("A player gave me 3 bread.", 1, Optional.of(PLAYER), Optional.of("trade"))));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"),
                mood(event("Tom sold me 1 iron ingot for 3 emerald.", 1)));
    }

    @Test
    void aMoodPassesWhenItsWindowDoes() {
        assertEquals(Optional.of("still shaken from being hurt not long ago"),
                mood(event("I caught fire and got clear of it.", 20)));
        assertEquals(Optional.empty(), mood(event("I caught fire and got clear of it.", 21)));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"),
                mood(event("Mara bought 6 bread from me for 2 emerald.", 10)));
        assertEquals(Optional.empty(), mood(event("Mara bought 6 bread from me for 2 emerald.", 11)));
        assertEquals(Optional.of("in good spirits after a good bit of trade earlier"),
                mood(event("Mara bought 6 bread from me for 2 emerald.", 3), event("I had to run from a threat.", 40)),
                "an old fright gives way to a fresh trade");
    }

    @Test
    void talkAnotherCharactersMemoriesAPresentGivenAwayAndTheFutureLeaveNothing() {
        ActorMemoryEntry talkOfDanger = new ActorMemoryEntry(UUID.randomUUID(), CHARACTER,
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,
                        NOW.minus(Duration.ofMinutes(1))), "Sam warned me of zombies by the river.",
                NOW.minus(Duration.ofMinutes(1)), Optional.of(PLAYER), Optional.of("danger"), false, java.util.Optional.empty());
        ActorMemoryEntry othersBlow = new ActorMemoryEntry(UUID.randomUUID(), UUID.randomUUID(),
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT,
                        NOW.minus(Duration.ofMinutes(1))), "A player attacked me.", NOW.minus(Duration.ofMinutes(1)),
                Optional.of(PLAYER), Optional.of("danger"), false, java.util.Optional.empty());

        assertEquals(Optional.empty(), mood(talkOfDanger));
        assertEquals(Optional.empty(), mood(othersBlow));
        assertEquals(Optional.empty(), mood(event("Mara had 2 bread from me as a gift.", 1)));
        assertEquals(Optional.empty(), mood(event("A player was building with oak planks near me.", 1,
                Optional.of(PLAYER), Optional.of("places"))));
        assertEquals(Optional.empty(), mood(event("I had to run from a threat.", -1)), "nothing that has not happened");
        assertEquals(Optional.empty(), mood());
    }

    private static Optional<String> mood(ActorMemoryEntry... memories) {
        return LingeringMood.of(List.of(memories), CHARACTER, NOW);
    }

    private static ActorMemoryEntry event(String line, int minutesAgo) {
        return event(line, minutesAgo, Optional.empty(), Optional.empty());
    }

    private static ActorMemoryEntry event(String line, int minutesAgo, Optional<UUID> player, Optional<String> topic) {
        Instant when = NOW.minus(Duration.ofMinutes(minutesAgo));
        return new ActorMemoryEntry(UUID.randomUUID(), CHARACTER,
                new ActorMemorySource(UUID.randomUUID(), ActorMemorySource.Kind.OBSERVED_EVENT, when), line, when,
                player, topic, false, java.util.Optional.empty());
    }
}
