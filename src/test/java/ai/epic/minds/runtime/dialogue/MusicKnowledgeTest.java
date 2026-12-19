package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.minds.runtime.dialogue.HeardMusicPort.Tune;
import ai.epic.minds.runtime.dialogue.MusicTaste.Kind;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks for how {@link MusicKnowledge} words the music a resident hears: what is told of
 * each tune, whose it is said to be, that paused and inaudible music is left out, and that nothing
 * is told without a port, a body position or a tune. The music is hand-made; no music plugin, Core
 * or model is read.
 */
final class MusicKnowledgeTest {
    private final UUID world = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID someoneElse = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), player,
            "Sam", "Bob");
    private final WorldPosition here = new WorldPosition(world, "minecraft:overworld", 10, 64, -5, 0f, 0f);

    @Test
    void residentConversationUsesOnlyAudibleBystanderMusicAndNoPlayerIdentity() {
        HeardMusicPort port = (id, x, y, z) -> x == 10 ? List.of(new Tune(false, "A Song", "Artist", "folk",
                2000, 0.7, false, 1, 100, "One line", Optional.of(player))) : List.of();
        var music = new MusicKnowledge(() -> Optional.of(port), actor -> actor.equals(target.actorId())
                ? Optional.of(here) : Optional.of(new WorldPosition(world, "minecraft:overworld", 50, 64, 50, 0f, 0f)));
        JsonObject heard = music.forResident(target.actorId(), target.characterId()).orElseThrow();
        assertTrue(heard.toString().contains("of someone else"));
        assertFalse(heard.toString().contains(player.toString()));
        assertFalse(heard.toString().contains(target.actorId().toString()));
        assertTrue(music.forResident(UUID.randomUUID(), UUID.randomUUID()).isEmpty());
    }

    @Test
    void aTuneIsToldByWhatABystanderWouldKnowAndByWhatTheCharacterMakesOfItsKind() {
        MusicTaste taste = new MusicTaste(Level.LOW, Kind.FOLK, Kind.ROCK);
        JsonObject context = MusicKnowledge.context(List.of(
                new Tune(false, "Black Dog", "Led Zeppelin", "Hard Rock", 1971, 0.9, false, 3, 7_500, "Hey, hey, mama",
                        Optional.of(player)),
                new Tune(true, "The Parting Glass", "", "Folk", 0, 0.1, false, 0, 30, "", Optional.of(someoneElse))),
                taste, Optional.of(player));

        assertEquals(taste.words(), context.get("what_you_make_of_music").getAsString());
        JsonArray playing = context.getAsJsonArray("playing");
        assertEquals("{\"song\":\"Black Dog\",\"by\":\"Led Zeppelin\",\"kind\":\"Hard Rock\",\"from_the_year\":1971,"
                + "\"how_loud_it_is_here\":\"very loud\",\"it_comes_from\":\"3 music boxes playing together, those of the "
                + "one you are talking with\",\"it_has_played_for\":\"hours on end: about 2 hours\","
                + "\"the_words_being_sung_now\":\"Hey, hey, mama\",\"to_your_ear\":\"the kind of music you cannot abide\"}",
                playing.get(0).toString());
        assertEquals("{\"song\":\"The Parting Glass\",\"kind\":\"Folk\",\"how_loud_it_is_here\":\"faint\","
                + "\"it_comes_from\":\"the thing worn over the ears of someone else, turned up loud enough for you to "
                + "hear\",\"it_has_played_for\":\"it has only just begun\",\"to_your_ear\":\"the kind of music you like "
                + "best\"}", playing.get(1).toString());
        assertFalse(context.toString().contains(player.toString()) || context.toString().contains(someoneElse.toString()),
                "no identifier reaches the model");
    }

    @Test
    void loudnessAndLengthAreSaidInRoundWords() {
        assertEquals("faint", MusicKnowledge.loudness(0.05));
        assertEquals("easy to hear", MusicKnowledge.loudness(0.2));
        assertEquals("loud", MusicKnowledge.loudness(0.5));
        assertEquals("very loud", MusicKnowledge.loudness(1.0));
        assertEquals("a few minutes", MusicKnowledge.duration(300));
        assertEquals("a good while, half an hour or so", MusicKnowledge.duration(1_500));
        assertEquals("about an hour", MusicKnowledge.duration(3_600));
        assertEquals("hours on end: about 9 hours", MusicKnowledge.duration(32_000));
    }

    @Test
    void pausedOrInaudibleMusicIsNotHeardAndOnlyTheNearestTunesAreTold() {
        HeardMusicPort port = (worldId, x, y, z) -> {
            assertEquals(world, worldId);
            assertEquals(10.0, x);
            return List.of(tune("Paused", 0.0, true), tune("Walled Off", 0.0, false), tune("First", 0.5, false),
                    tune("Second", 0.4, false), tune("Third", 0.3, false));
        };

        JsonObject heard = new MusicKnowledge(() -> Optional.of(port), actor -> Optional.of(here)).forTurn(target)
                .orElseThrow();

        JsonArray playing = heard.getAsJsonArray("playing");
        assertEquals(MusicKnowledge.MAX_TUNES, playing.size());
        assertEquals("First", playing.get(0).getAsJsonObject().get("song").getAsString());
        assertEquals("Second", playing.get(1).getAsJsonObject().get("song").getAsString());
        assertEquals("a music box, that of someone else",
                playing.get(0).getAsJsonObject().get("it_comes_from").getAsString(), "an owner who is not online is someone else");
    }

    @Test
    void withoutAMusicPluginABodyPositionOrATuneNothingIsTold() {
        HeardMusicPort silence = (worldId, x, y, z) -> List.of(tune("Paused", 0.0, true));
        HeardMusicPort playing = (worldId, x, y, z) -> List.of(tune("First", 0.5, false));

        assertTrue(MusicKnowledge.none().forTurn(target).isEmpty());
        assertTrue(new MusicKnowledge(() -> Optional.of(silence), actor -> Optional.of(here)).forTurn(target).isEmpty());
        assertTrue(new MusicKnowledge(() -> Optional.of(playing), actor -> Optional.empty()).forTurn(target).isEmpty());
        assertTrue(new MusicKnowledge(() -> { throw new NoClassDefFoundError("music plugin gone"); },
                actor -> Optional.of(here)).forTurn(target).isEmpty());
        assertTrue(new MusicKnowledge(() -> Optional.of((worldId, x, y, z) -> { throw new IllegalStateException("private"); }),
                actor -> Optional.of(here)).forTurn(target).isEmpty());
        assertTrue(new MusicKnowledge(() -> Optional.of(playing), actor -> Optional.of(here)).forTurn(target).isPresent());
    }

    private static Tune tune(String title, double loudness, boolean paused) {
        return new Tune(false, title, "", "", 0, loudness, paused, 1, 600, "", Optional.empty());
    }
}
