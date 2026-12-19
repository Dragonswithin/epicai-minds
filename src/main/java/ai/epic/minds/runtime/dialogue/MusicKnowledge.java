package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.WorldPosition;
import ai.epic.minds.runtime.dialogue.HeardMusicPort.Tune;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What one resident hears of the music played near it, and what it makes of that, for a turn of
 * conversation.
 *
 * <p>{@link TurnKnowledge} asks {@link #forTurn} before each model call. The answer is what
 * {@link PlayerDialogueGrounding} puts in the context as
 * {@code music_you_can_hear_and_may_remark_on}: the character's own taste ({@link MusicTaste}) and
 * up to {@link #MAX_TUNES} pieces of music audible where its body stands, each with its title,
 * artist, kind and year as the music library has them, how loud it is there, whether it comes from
 * a speaker or from headphones, whose it is (the one it is talking with, or somebody else), how
 * long it has gone on, the line being sung, and whether it is the kind the character likes best or
 * cannot abide. So a villager who dislikes rock can tell the player to turn it off, and one kept
 * company by a tune it loves can say so; what it says is the model's, in keeping with its nature.
 *
 * <p>A resident knows only what a bystander would: music that is paused or cannot be heard where
 * it stands is left out, so headphones worn quietly tell it nothing. No player's account name, no
 * position and no identifier is included: a tune's owner is told only as the one the resident is
 * talking with or as someone else. A song's whole words are never included, only the line being
 * sung. With no port (no music plugin), no body position or nothing to hear, there is no entry.
 * Server thread only; it reads live state through its suppliers, keeps nothing and changes nothing.
 */
public final class MusicKnowledge {
    /** Most pieces of music told of in one turn, nearest first. */
    public static final int MAX_TUNES = 2;
    /** Longest title, artist, genre or sung line told, in characters; a longer one is cut. */
    static final int MAX_WORDS = 120;

    private final Supplier<Optional<HeardMusicPort>> port;
    private final Function<UUID, Optional<WorldPosition>> position;

    /**
     * @param port the music plugin's port, resolved at each use so a lost provider answers nothing
     * @param position where the body of the resident with this Core actor id stands now
     */
    public MusicKnowledge(Supplier<Optional<HeardMusicPort>> port, Function<UUID, Optional<WorldPosition>> position) {
        this.port = Objects.requireNonNull(port, "port");
        this.position = Objects.requireNonNull(position, "position");
    }

    /** A source that hears no music. */
    public static MusicKnowledge none() {
        return new MusicKnowledge(Optional::empty, actor -> Optional.empty());
    }

    /** The music entry for this conversation's resident now, or empty when it hears none. */
    public Optional<JsonObject> forTurn(DialogueTarget target) {
        Objects.requireNonNull(target, "target");
        List<Tune> heard = heard(target.actorId()).stream().limit(MAX_TUNES).toList();
        return heard.isEmpty() ? Optional.empty()
                : Optional.of(context(heard, MusicTaste.of(target.characterId()), Optional.of(target.playerId())));
    }

    /** Music at one resident's body for its already-admitted talk with another resident. */
    public Optional<JsonObject> forResident(UUID actor, UUID character) {
        List<Tune> tunes = heard(actor);
        return tunes.isEmpty() ? Optional.empty() : Optional.of(context(tunes, MusicTaste.of(character), Optional.empty()));
    }

    /** Actual audible music for the bounded event-memory owner; no player dialogue is required. */
    public Optional<HeardMusicMemories.Observation> observation(UUID actor, UUID character) {
        return heard(actor).stream().filter(tune -> tune.loudness() >= 0.4).findFirst()
                .map(tune -> new HeardMusicMemories.Observation(actor, character, tune.title(), tune.artist(),
                        tune.genre(), tune.loudness(), tune.owner()));
    }

    private List<Tune> heard(UUID actor) {
        try {
            Optional<HeardMusicPort> provider = Objects.requireNonNull(port.get(), "port");
            Optional<WorldPosition> here = provider.isEmpty() ? Optional.empty() : position.apply(actor);
            if (here.isEmpty()) {
                return List.of();
            }
            WorldPosition at = here.orElseThrow();
            return provider.orElseThrow().heardAt(at.worldId(), at.x(), at.y(), at.z()).stream()
                    .filter(tune -> !tune.paused() && tune.loudness() > 0.0).limit(MAX_TUNES).toList();
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    /**
     * Words what a character hears.
     *
     * @param heard music that is playing and audible, nearest first
     * @param listener the player the character is talking with, whose own music is told as theirs
     */
    static JsonObject context(List<Tune> heard, MusicTaste taste, Optional<UUID> listener) {
        JsonObject context = new JsonObject();
        context.addProperty("what_you_make_of_music", taste.words());
        JsonArray playing = new JsonArray();
        for (Tune tune : heard) {
            JsonObject entry = new JsonObject();
            entry.addProperty("song", cut(tune.title()));
            if (!tune.artist().isBlank()) {
                entry.addProperty("by", cut(tune.artist()));
            }
            if (!tune.genre().isBlank()) {
                entry.addProperty("kind", cut(tune.genre()));
            }
            if (tune.year() > 0) {
                entry.addProperty("from_the_year", tune.year());
            }
            entry.addProperty("how_loud_it_is_here", loudness(tune.loudness()));
            entry.addProperty("it_comes_from", source(tune, listener));
            entry.addProperty("it_has_played_for", duration(tune.playingSeconds()));
            if (!tune.lineBeingSung().isBlank()) {
                entry.addProperty("the_words_being_sung_now", cut(tune.lineBeingSung()));
            }
            switch (taste.feeling(tune.genre())) {
                case LIKES -> entry.addProperty("to_your_ear", "the kind of music you like best");
                case DISLIKES -> entry.addProperty("to_your_ear", "the kind of music you cannot abide");
                case NEITHER -> { }
            }
            playing.add(entry);
        }
        context.add("playing", playing);
        return context;
    }

    private static String source(Tune tune, Optional<UUID> listener) {
        boolean theirs = listener.filter(player -> tune.owner().filter(player::equals).isPresent()).isPresent();
        String whose = theirs ? "of the one you are talking with" : "of someone else";
        if (tune.headphones()) {
            return "the thing worn over the ears " + whose + ", turned up loud enough for you to hear";
        }
        return (tune.speakers() > 1 ? tune.speakers() + " music boxes playing together, those " : "a music box, that ") + whose;
    }

    /** How loud a tune is where the character stands, from its loudness of 0 to 1. */
    static String loudness(double loudness) {
        return loudness < 0.15 ? "faint" : loudness < 0.4 ? "easy to hear" : loudness < 0.7 ? "loud" : "very loud";
    }

    /** How long music has gone on, in the round words a villager would use. */
    static String duration(long seconds) {
        if (seconds < 120) {
            return "it has only just begun";
        }
        if (seconds < 900) {
            return "a few minutes";
        }
        if (seconds < 2_700) {
            return "a good while, half an hour or so";
        }
        if (seconds < 5_400) {
            return "about an hour";
        }
        return "hours on end: about " + Math.round(seconds / 3_600.0) + " hours";
    }

    private static String cut(String words) {
        String plain = words.strip();
        return plain.length() > MAX_WORDS ? plain.substring(0, MAX_WORDS) : plain;
    }
}
