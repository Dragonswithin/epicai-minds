package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.util.Optional;
import java.util.UUID;

/** Typed taste response to an actual heard-music observation; never a player opinion/standing. */
final class MusicMemoryFeeling {
    record Annotation(String topic, String words) { }

    private MusicMemoryFeeling() { }

    static Annotation observed(UUID character, String genre) {
        return switch (MusicTaste.of(character).feeling(genre)) {
            case LIKES -> new Annotation("music_liked", " I enjoyed that kind of music.");
            case DISLIKES -> new Annotation("music_disliked", " That kind of music grated on me.");
            case NEITHER -> new Annotation("music", "");
        };
    }

    /** Free library titles and conversation prose can never masquerade as the typed response. */
    static Optional<MusicTaste.Feeling> held(ActorMemoryEntry memory) {
        if (memory.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT || memory.confidential()) {
            return Optional.empty();
        }
        return memory.topic().flatMap(topic -> switch (topic) {
            case "music_liked" -> Optional.of(MusicTaste.Feeling.LIKES);
            case "music_disliked" -> Optional.of(MusicTaste.Feeling.DISLIKES);
            default -> Optional.empty();
        });
    }

    static String mood(MusicTaste.Feeling feeling) {
        return switch (feeling) {
            case LIKES -> "in good spirits after hearing music you enjoyed earlier";
            case DISLIKES -> "a little irritated after loud music you disliked earlier";
            case NEITHER -> throw new IllegalArgumentException("Neutral music leaves no mood.");
        };
    }
}
