package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import java.util.Optional;

/**
 * What current public environment evidence makes firsthand, rather than folklore.
 * A realm key grants no visit history, nearby portal, route, people or dimension-rule
 * assumption. Custom/unknown keys add no vanilla lore; failed reads never call this owner.
 */
final class RealmKnowledge {
    private RealmKnowledge() { }

    static Optional<String> current(String dimensionKey) {
        String realm = switch (Objects.requireNonNull(dimensionKey, "dimensionKey")) {
            case "minecraft:overworld" -> "the Overworld";
            case "minecraft:the_nether" -> "the Nether";
            case "minecraft:the_end" -> "the End";
            default -> null;
        };
        return Optional.ofNullable(realm).map(place -> "You are in " + place + " now, so this realm is firsthand "
                + "rather than merely an old tale. This says nothing about earlier visits, other realms, local "
                + "people, portals or a way home: those need their own observations or memories.");
    }
}
