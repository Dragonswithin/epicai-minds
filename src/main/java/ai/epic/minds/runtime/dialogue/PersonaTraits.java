package ai.epic.minds.runtime.dialogue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A character's stable nature: where it stands on each {@link Trait}, its temper, and the subjects
 * it likes to talk about.
 *
 * <p>The nature is drawn from the character's own identity, so the same character always has the
 * same one, on every server start and with no storage, and a replacement character draws its own.
 * The draw is this class's own fixed arithmetic rather than a library generator, so it cannot
 * change under a runtime upgrade, and each trait, the temper and the two subjects have their own
 * places in the sequence ({@link #place}): adding a trait never changes what a character already
 * has. Most characters land near the middle of each
 * scale and few at its ends ({@link #WEIGHTS}), so with twelve traits nearly everyone is ordinary
 * in most ways and marked in a few: a village of plain people with the odd miser, chatterbox or
 * coward, which a language model left to invent natures would not produce.
 *
 * <p>The nature has three readers. {@link ResidentRolePrompt} puts {@link #nature} into the role
 * text, so the character speaks and decides in keeping with it, and with it the few traits it
 * stands furthest out on as rules of conduct ({@link NatureConduct}). {@link TurnMemories} reads its
 * gossip, its discretion and {@link #favouriteTopics} to decide, in code, what it passes on of
 * what other players told it. The owner of resident behavior
 * receives {@link Level#value} for generosity, sociability and shrewdness once (see
 * {@link ResidentNaturePort}) and applies them in its own policies, so a tight-fisted villager
 * also shares less with its neighbours, and a shrewd one asks more of them and of a player,
 * without any conversation or model call. No trait lets a
 * character misstate a fact: candour is about opinions, flattery to bluntness, and what a
 * character knows still comes only from its context. This value is pure and immutable.
 *
 * @param levels the character's level on every trait
 * @param temperament one word for its temper
 * @param subjects two things it likes to talk about, in the words the role text uses
 */
public record PersonaTraits(Map<Trait, Level> levels, String temperament, List<String> subjects) {
    /** Chances, out of their sum, of each {@link Level} from lowest to highest. */
    static final int[] WEIGHTS = {1, 2, 4, 2, 1};
    private static final String[] TEMPERAMENTS = {"cheerful", "dour", "anxious", "proud", "gentle", "blunt", "dreamy",
            "stern", "wry", "patient", "restless", "curious"};
    private static final String[] SUBJECTS = {"the weather and the seasons", "prices and a good bargain",
            "who is building what", "who comes and goes", "food and cooking", "the old tales",
            "the night and its monsters", "animals", "your own trade", "your neighbours", "the land hereabouts",
            "how things used to be"};
    /** The topic word a stored memory uses for each of {@link #SUBJECTS}, in the same order. */
    static final String[] SUBJECT_TOPICS = {"weather", "trade", "building", "travel", "food", "tales", "danger",
            "animals", "work", "people", "places", "past"};
    /** How many traits were drawn before the two subjects were given the places after them. */
    private static final int FIRST_TRAITS = 11;
    /** The place of the first of a character's two subjects; the second has the next one. */
    private static final int SUBJECTS_PLACE = FIRST_TRAITS + 2;

    public PersonaTraits {
        Objects.requireNonNull(temperament, "temperament");
        EnumMap<Trait, Level> copy = new EnumMap<>(Objects.requireNonNull(levels, "levels"));
        if (copy.size() != Trait.values().length) {
            throw new IllegalArgumentException("A nature has a level on every trait.");
        }
        levels = Collections.unmodifiableMap(copy);
        subjects = List.copyOf(subjects);
    }

    /**
     * One scale of a character's nature. The order is fixed: each trait is drawn at its own place
     * in the character's sequence ({@link PersonaTraits#place}), so new traits are added at the
     * end.
     */
    public enum Trait {
        /** How freely it parts with what it owns. */
        GENEROSITY("tight-fisted: you hate to part with anything, and it shows", "careful with what you own, and slow to share",
                "open-handed, glad to help a neighbour", "generous to a fault: you would give away your last loaf"),
        /** How much it seeks and enjoys company. */
        SOCIABILITY("solitary: you keep to yourself and say little", "reserved, and slow to warm to strangers",
                "friendly, and glad of a chat", "fond of company above all, and you talk readily"),
        /** How it meets danger. */
        COURAGE("timid: danger frightens you badly, and you say so", "cautious, and no lover of risk",
                "steady when there is danger about", "bold to the point of recklessness"),
        /** How it takes to work. */
        DILIGENCE("idle whenever you can get away with it", "in no hurry over your work",
                "hard-working, and proud of a job done well", "never easy unless you are busy"),
        /** How much other people's doings interest it. */
        CURIOSITY("incurious: other people's business bores you", "not one to ask questions",
                "curious about unfamiliar details", "fascinated by what strangers have seen, and quick to pick up on a telling detail"),
        /** How readily it believes and relies on people. */
        TRUST("suspicious of strangers until they have proved themselves", "wary of people you do not know",
                "inclined to take people at their word", "trusting, perhaps too trusting"),
        /** How plainly it gives its opinion: flattery at one end, bluntness at the other. Never about facts. */
        CANDOUR("a flatterer: you tell people what they would like to hear about themselves",
                "tactful, and slow to give an unwelcome opinion", "plain-spoken about what you think",
                "blunt: you say what you think of a thing, welcome or not"),
        /** How much it jokes. */
        HUMOUR("solemn: jokes are lost on you", "serious-minded", "quick with a dry remark",
                "a joker: you can seldom resist a jest"),
        /** How it bears being kept, questioned or pestered. */
        PATIENCE("short with anyone who keeps you or pesters you", "easily irritated", "patient with questions",
                "endlessly patient"),
        /** How well it keeps what it is told in confidence. */
        DISCRETION("unable to keep a secret", "loose-tongued once you get going",
                "discreet about what you are told", "close-mouthed: a confidence is safe with you"),
        /** How much it likes to talk about other people. */
        GOSSIP("no gossip: you do not talk about people behind their backs", "slow to talk about other people",
                "fond of a bit of gossip", "a great gossip: you love to pass on what you have heard"),
        /** How hard it bargains. */
        SHREWDNESS("no hand at a bargain: you take the first price you are offered",
                "easy over prices, and soon content with a deal", "shrewd in a bargain, and slow to take a first offer",
                "a hard bargainer: you never take a first offer and part with nothing cheaply");

        private final String[] words;

        Trait(String veryLow, String low, String high, String veryHigh) {
            this.words = new String[] {veryLow, low, high, veryHigh};
        }

        /** How a character at this level reads after "You are ", or empty in the middle, which goes unsaid. */
        String words(Level level) {
            return switch (level) {
                case VERY_LOW -> words[0];
                case LOW -> words[1];
                case MIDDLE -> "";
                case HIGH -> words[2];
                case VERY_HIGH -> words[3];
            };
        }
    }

    /** A place on a five-step scale; {@link #value} is the number handed to the behavior owner. */
    public enum Level {
        VERY_LOW(0.1), LOW(0.3), MIDDLE(0.5), HIGH(0.7), VERY_HIGH(0.9);

        private final double value;

        Level(double value) {
            this.value = value;
        }

        /** The level as a number from 0 to 1, where 0.5 is neither one way nor the other. */
        public double value() {
            return value;
        }
    }

    /**
     * The first place in a character's sequence that no trait, temper or subject has. A drawn
     * quality kept outside this record, such as {@link MusicTaste}, takes places from here on
     * through {@link #draw}, and a trait added later must be placed after whatever has claimed
     * them: {@link MusicTaste} holds this place and the two after it.
     */
    static final int FIRST_FREE_PLACE = 16;

    /**
     * The draw at one place of a character's sequence, for a quality of its nature that this
     * record does not hold. The same character and place always give the same number.
     */
    static long draw(UUID characterId, int place) {
        if (place < FIRST_FREE_PLACE) {
            throw new IllegalArgumentException("That place belongs to a trait, the temper or a subject.");
        }
        return mix(seed(characterId) + place);
    }

    private static long seed(UUID characterId) {
        Objects.requireNonNull(characterId, "characterId");
        return characterId.getMostSignificantBits() ^ Long.rotateLeft(characterId.getLeastSignificantBits(), 31);
    }

    /** The level a draw lands on, by {@link #WEIGHTS}. */
    static Level levelOf(long draw) {
        return level(draw);
    }

    /** The nature of the character with this identity. */
    public static PersonaTraits of(UUID characterId) {
        long seed = seed(characterId);
        EnumMap<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, level(mix(seed + place(trait))));
        }
        int first = (int) Long.remainderUnsigned(mix(seed + SUBJECTS_PLACE), SUBJECTS.length);
        int second = (first + 1 + (int) Long.remainderUnsigned(mix(seed + SUBJECTS_PLACE + 1), SUBJECTS.length - 1))
                % SUBJECTS.length;
        return new PersonaTraits(levels,
                TEMPERAMENTS[(int) Long.remainderUnsigned(mix(seed + 3), TEMPERAMENTS.length)],
                List.of(SUBJECTS[first], SUBJECTS[second]));
    }

    /**
     * Where a trait is drawn in a character's sequence. Places 1 and 2 are generosity and
     * sociability and place 3 the temper, as first drawn; the rest of the first eleven traits
     * follow, then the two subjects ({@link #SUBJECTS_PLACE}), and a trait added since comes after
     * those. A place once given is never given to anything else, which is what keeps the nature of
     * a character that already has one as it was. Shrewdness, the twelfth trait, has place 15; the
     * places from {@link #FIRST_FREE_PLACE} on are spoken for there.
     */
    static int place(Trait trait) {
        int ordinal = trait.ordinal();
        if (ordinal < 2) {
            return ordinal + 1;
        }
        return ordinal < FIRST_TRAITS ? ordinal + 2 : ordinal + 4;
    }

    /** The character's level on one trait. */
    public Level level(Trait trait) {
        return levels.get(Objects.requireNonNull(trait, "trait"));
    }

    /** How freely the character parts with what it owns. */
    public Level generosity() {
        return level(Trait.GENEROSITY);
    }

    /** How much it seeks and enjoys company. */
    public Level sociability() {
        return level(Trait.SOCIABILITY);
    }

    /**
     * The subjects it likes to talk about, as the topic words stored memories carry. They are the
     * subjects a character that gossips only a little will pass anything on about.
     */
    public List<String> favouriteTopics() {
        List<String> topics = new ArrayList<>();
        for (String subject : subjects) {
            for (int index = 0; index < SUBJECTS.length; index++) {
                if (SUBJECTS[index].equals(subject)) {
                    topics.add(SUBJECT_TOPICS[index]);
                }
            }
        }
        return List.copyOf(topics);
    }

    /**
     * The nature in the words the role text uses, addressed to the character: its temper, each
     * trait on which it stands away from the middle, and what it likes to talk about. A trait in
     * the middle goes unsaid, so no two characters read alike and the text stays short.
     */
    public String nature() {
        return subjects.isEmpty() ? disposition() : disposition() + " You like to talk about "
                + String.join(" and ", subjects) + ".";
    }

    /** Temperament and conduct apply even when the visitor chooses a different subject. */
    String disposition() {
        List<String> marked = new ArrayList<>();
        for (Trait trait : Trait.values()) {
            String words = trait.words(level(trait));
            if (!words.isEmpty()) {
                marked.add(words);
            }
        }
        StringBuilder text = new StringBuilder("You are ").append(temperament).append(" by temper.");
        if (!marked.isEmpty()) {
            text.append(" You are ").append(String.join("; ", marked)).append('.');
        }
        return text.toString();
    }

    private static Level level(long draw) {
        int total = 0;
        for (int weight : WEIGHTS) {
            total += weight;
        }
        long pick = Long.remainderUnsigned(draw, total);
        for (Level level : Level.values()) {
            pick -= WEIGHTS[level.ordinal()];
            if (pick < 0) {
                return level;
            }
        }
        return Level.MIDDLE;
    }

    /** The SplitMix64 finalizer: spreads nearby seeds across all 64 bits. */
    private static long mix(long value) {
        long z = value * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
