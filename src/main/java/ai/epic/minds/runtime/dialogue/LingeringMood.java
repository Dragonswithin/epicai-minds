package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy.Lingering;
import ai.epic.minds.runtime.ingest.ExchangeMemoryPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The mood a resident is left in by what happened to it a while ago: a blow, a fright, a threat
 * it saw off, a good bit of trade.
 *
 * <p>{@link Mood} reads only what the body feels this moment, so a resident struck last night or
 * pleased with a sale this morning sounded no different an hour later. This owner reads the
 * character's own event memories, the lines Core's journal leaves ({@link CoreEventMemoryPolicy}
 * and {@link ExchangeMemoryPolicy}, which recognize their own lines), and gives the one mood the
 * most pressing of them still leaves: being hurt, then a fright, then pride at a threat seen off,
 * each for {@link #UNSETTLED_FOR}, then good spirits after a trade, for {@link #PLEASED_FOR}.
 * Older events leave nothing, and so does every conversation memory.
 *
 * <p>The mood is in words that follow "You are", like {@link Mood}'s, and says what befell the
 * character and never who did it: a resident shaken by a player's blow does not let that player's
 * doing slip to someone else by its mood, and what it tells of other people stays
 * {@link TurnMemories}' to decide. {@link PlayerDialogueGrounding} gives it only when the body's
 * present state gives no mood, which is always the more pressing. Nothing is stored; it passes
 * when its window does. Pure; reads no clock but the instant it is given.
 */
public final class LingeringMood {
    /** How long a hurt, a fright or a threat seen off stays with a resident: about one game day. */
    static final Duration UNSETTLED_FOR = Duration.ofMinutes(20);
    /** How long a good bit of trade keeps a resident in good spirits. */
    static final Duration PLEASED_FOR = Duration.ofMinutes(10);

    private LingeringMood() {
    }

    /**
     * The mood the character's recent events leave it in, in words that follow "You are".
     *
     * @param recalled the character's memories as storage returned them, in any order
     * @param characterId the character whose mood it is; another character's memories count for nothing
     * @param now the time the turn is made
     * @return the most pressing mood still left, or empty when nothing recent weighs on it
     */
    public static Optional<String> of(List<ActorMemoryEntry> recalled, UUID characterId, Instant now) {
        Objects.requireNonNull(recalled, "recalled");
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(now, "now");
        boolean hurt = false;
        boolean fright = false;
        boolean pride = false;
        Instant tradeAt = null;
        Instant musicAt = null;
        MusicTaste.Feeling musicFeeling = null;
        for (ActorMemoryEntry memory : recalled) {
            if (!memory.memoryIdentity().equals(characterId)) {
                continue;
            }
            Instant when = memory.source().occurredAt();
            if (when.isAfter(now)) {
                continue;
            }
            Optional<Lingering> left = CoreEventMemoryPolicy.lingering(memory);
            if (left.isPresent() && within(when, now, UNSETTLED_FOR)) {
                hurt |= left.orElseThrow() == Lingering.HURT;
                fright |= left.orElseThrow() == Lingering.FRIGHT;
                pride |= left.orElseThrow() == Lingering.PRIDE;
            } else if (ExchangeMemoryPolicy.pleasing(memory) && within(when, now, PLEASED_FOR)) {
                if (tradeAt == null || when.isAfter(tradeAt)) {
                    tradeAt = when;
                }
            }
            var music = MusicMemoryFeeling.held(memory);
            if (music.isPresent() && within(when, now, PLEASED_FOR) && (musicAt == null || when.isAfter(musicAt))) {
                musicAt = when;
                musicFeeling = music.orElseThrow();
            }
        }
        if (hurt) {
            return Optional.of("still shaken from being hurt not long ago");
        }
        if (fright) {
            return Optional.of("still jumpy after a fright earlier");
        }
        if (pride) {
            return Optional.of("pleased with yourself for seeing off a threat earlier");
        }
        if (musicAt != null && (tradeAt == null || musicAt.isAfter(tradeAt))) {
            return Optional.of(MusicMemoryFeeling.mood(musicFeeling));
        }
        return tradeAt != null ? Optional.of("in good spirits after a good bit of trade earlier") : Optional.empty();
    }

    private static boolean within(Instant when, Instant now, Duration lasts) {
        return Duration.between(when, now).compareTo(lasts) <= 0;
    }
}
