package ai.epic.minds.memory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Turns a name as people say it into the one key that what is said of its bearer is kept under.
 *
 * <p>A resident knows people by the names they gave it, and what it is told about somebody is
 * told about a name. So a view formed from hearsay belongs to whoever goes by that name, and is
 * stored as a memory whose counterpart is not a player or a resident but {@link #id}: a UUID made
 * from the name's key. The key is the first word of the name that is not a title, in lower case,
 * so "Sir Garrick", "garrick" and "Garrick of Quillhaven" are one person to a village, and two
 * people who go by Garrick share what is said of Garrick. {@link #heardIn} turns a line somebody
 * said into the ids it may be asking after, so that what is kept under a name can be found when
 * the name comes up. Pure; it reads nothing.
 */
public final class NameKey {
    /** Words that come before a name without being it. */
    private static final Set<String> TITLES = Set.of("sir", "lady", "lord", "dame", "master", "mistress", "mister",
            "mr", "mrs", "miss", "old", "young", "brother", "sister", "father", "mother", "captain", "doctor", "the");
    private static final String NAMESPACE = "epicai-minds:name:";

    private NameKey() {
    }

    /**
     * The key of a name: its first word of two letters or more that is not a title, in lower case.
     *
     * @return empty when the name holds no such word
     */
    public static Optional<String> of(String name) {
        if (name == null) {
            return Optional.empty();
        }
        for (String word : name.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{M}'’-]+")) {
            if (word.length() >= 2 && !TITLES.contains(word)) {
                return Optional.of(word);
            }
        }
        return Optional.empty();
    }

    /** The id that what is said of this name's bearer is stored under; empty when the name has no key. */
    public static Optional<UUID> id(String name) {
        return of(name).map(key -> UUID.nameUUIDFromBytes((NAMESPACE + key).getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * The ids of the names a line may be asking after: {@link #id} of each of its words that could
     * be a name's key, those written with a capital first and then the rest, each in the order
     * said and once, a possessive ending left off ("Hilda's" asks after Hilda). Any word of two
     * letters or more that is not a title could be a key, so most of these ids belong to nobody:
     * they matter only where something is kept under one.
     *
     * @param most how many ids to return at most
     */
    public static Set<UUID> heardIn(String line, int most) {
        Set<UUID> heard = new LinkedHashSet<>();
        if (line == null || most < 1) {
            return heard;
        }
        List<String> plain = new ArrayList<>();
        for (String said : line.split("[^\\p{L}\\p{M}'’-]+")) {
            String word = said.replaceFirst("['’][sS]$", "");
            if (word.isEmpty()) {
                continue;
            }
            if (!Character.isUpperCase(word.codePointAt(0))) {
                plain.add(word);
            } else if (heard.size() < most) {
                id(word).ifPresent(heard::add);
            }
        }
        for (String word : plain) {
            if (heard.size() == most) {
                break;
            }
            id(word).ifPresent(heard::add);
        }
        return heard;
    }
}
