package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What a character makes of music: how much it cares for any, the kind it likes best and the kind
 * it cannot abide.
 *
 * <p>Music reaches a resident from the speakers and headphones players bring (NavidromeCraft), and
 * the maintainer asked for villagers who have something to say about it: one who dislikes rock telling a
 * player to turn it off. None of a character's twelve traits is about music, so its taste is drawn
 * here, from the character's own identity like the rest of its nature ({@link PersonaTraits#draw},
 * places {@link PersonaTraits#FIRST_FREE_PLACE} and the two after it): the same character always
 * has the same taste, with no storage, and a replacement draws its own. The kind it dislikes is
 * never the kind it likes.
 *
 * <p>{@link MusicKnowledge} is its one reader: it words the taste for a turn in which music can be
 * heard and says of each tune whether it is the kind the character likes or cannot abide
 * ({@link #feeling}). A {@link Kind} is found from a music library's own genre word by the plain
 * words in it; a genre that fits none is judged by nobody's taste. This value is pure and
 * immutable.
 *
 * @param fondness how much it cares for music at all
 * @param liked the kind it likes best
 * @param disliked the kind it cannot abide
 */
public record MusicTaste(PersonaTraits.Level fondness, Kind liked, Kind disliked) {
    /** A broad kind of music, with the words of a music library's genres that belong to it. */
    public enum Kind {
        /** Rock, metal and punk. */
        ROCK("loud, driving music with hard drums", "rock", "metal", "punk", "grunge", "hardcore"),
        /** Electronic dance music. */
        DANCE("thumping dance music made by machines", "electro", "dance", "techno", "house", "trance", "edm", "dubstep",
                "drum and bass", "drum & bass", "synth", "disco"),
        /** Rap and hip hop. */
        RAP("rhymes spoken fast over a beat", "hip hop", "hip-hop", "hiphop", "rap", "trap"),
        /** Jazz, blues and soul. */
        JAZZ("slow, wandering horns and blue notes", "jazz", "blues", "soul", "swing", "funk", "r&b", "rnb"),
        /** Classical, orchestral and ambient music. */
        CLASSICAL("grand old music of many instruments", "classical", "orchestra", "symphon", "baroque", "opera", "ambient",
                "soundtrack", "score", "new age", "instrumental"),
        /** Folk and country. */
        FOLK("plain songs sung to a fiddle or a few strings", "folk", "country", "bluegrass", "celtic", "acoustic",
                "singer"),
        /** Pop. */
        POP("bright, catchy songs", "pop");

        private final String words;
        private final List<String> genreWords;

        Kind(String words, String... genreWords) {
            this.words = words;
            this.genreWords = List.of(genreWords);
        }

        /** The kind as a villager would put it. */
        public String words() {
            return words;
        }

        /**
         * The kind a library's genre belongs to, by the first kind, in this order, one of whose
         * words the genre holds; empty for a genre that is blank or fits none.
         */
        public static Optional<Kind> of(String genre) {
            String lower = Objects.requireNonNull(genre, "genre").toLowerCase(Locale.ROOT);
            for (Kind kind : values()) {
                for (String word : kind.genreWords) {
                    if (lower.contains(word)) {
                        return Optional.of(kind);
                    }
                }
            }
            return Optional.empty();
        }
    }

    /** What a character makes of one tune by its kind alone. */
    public enum Feeling {
        LIKES, DISLIKES, NEITHER
    }

    public MusicTaste {
        Objects.requireNonNull(fondness, "fondness");
        Objects.requireNonNull(liked, "liked");
        Objects.requireNonNull(disliked, "disliked");
        if (liked == disliked) {
            throw new IllegalArgumentException("A character does not dislike the kind of music it likes best.");
        }
    }

    /** The taste of the character with this identity. */
    public static MusicTaste of(UUID characterId) {
        Kind[] kinds = Kind.values();
        int liked = (int) Long.remainderUnsigned(PersonaTraits.draw(characterId, PersonaTraits.FIRST_FREE_PLACE + 1),
                kinds.length);
        int disliked = (liked + 1 + (int) Long.remainderUnsigned(
                PersonaTraits.draw(characterId, PersonaTraits.FIRST_FREE_PLACE + 2), kinds.length - 1)) % kinds.length;
        return new MusicTaste(PersonaTraits.levelOf(PersonaTraits.draw(characterId, PersonaTraits.FIRST_FREE_PLACE)),
                kinds[liked], kinds[disliked]);
    }

    /** What the character makes of a tune of this genre: by its kind, or neither when the genre fits none. */
    public Feeling feeling(String genre) {
        Optional<Kind> kind = Kind.of(genre);
        if (kind.isEmpty()) {
            return Feeling.NEITHER;
        }
        return kind.orElseThrow() == liked ? Feeling.LIKES : kind.orElseThrow() == disliked ? Feeling.DISLIKES
                : Feeling.NEITHER;
    }

    /** The taste in words addressed to the character, for a turn in which it can hear music. */
    public String words() {
        String care = switch (fondness) {
            case VERY_LOW -> "You have no ear for music: most of it is noise to you, and you would sooner have quiet.";
            case LOW -> "You care little for music and soon tire of it.";
            case MIDDLE -> "You like a tune well enough.";
            case HIGH -> "You are fond of music.";
            case VERY_HIGH -> "You love music and will stop whatever you are doing to listen.";
        };
        return care + " What pleases you most is " + liked.words() + "; what you cannot abide is " + disliked.words() + ".";
    }
}
