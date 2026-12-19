package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Words, for {@code /minds natures} ({@link MindsOperatorCommand}), the drawn nature of each resident
 * near an operator in the terms that decide what it does with talk of other people, so that a
 * scripted player's scenario chooses the resident it needs by rule and not by name (team-lead,
 * 2026-11-15, after the world reset left the scenarios' named residents behind): a loose tongue
 * that sells, one that never talks of people, one that sells nothing, a night owl avoided or wanted.
 *
 * <p>The caller gives the residents it found, nearest first, on the server thread. Each of at most
 * {@link #MOST_LISTED} gets one line,
 * {@code Nature: <name> role=<profession> schedule=<schedule> free=<yes|no> talks_of_people=<yes|no>
 * sells_talk=<yes|no> sells_confidences=<yes|no> gossip=<level> discretion=<level> entity=<uuid>},
 * then {@code Natures: <n> of <found>}. Every word is decided by the same code that decides it in a
 * conversation: {@code talks_of_people} is a gossip above the lowest ({@link TurnMemories}, which
 * passes nothing of others on for the lowest), {@code sells_talk} is {@link PaidTalk#sells}, and
 * {@code sells_confidences} is that and {@link PaidTalk#sellsConfidences}; {@code free} is false for
 * a resident Villagers reports asleep, away, in danger or held ({@link FirstWords#quiet}). Pure: no
 * model is asked, nothing is read or stored, and the only names are residents' own.
 */
final class ResidentNatures {
    /** Most residents listed at once. */
    static final int MOST_LISTED = 12;

    private ResidentNatures() {
    }

    /** The lines for these residents, nearest first. */
    static List<String> lines(List<ResidentStrangers.Candidate> nearestFirst) {
        Objects.requireNonNull(nearestFirst, "nearestFirst");
        List<String> lines = new ArrayList<>();
        nearestFirst.stream().limit(MOST_LISTED).forEach(candidate -> lines.add(line(candidate)));
        lines.add("Natures: " + (lines.size()) + " of " + nearestFirst.size());
        return lines;
    }

    /** One resident's line. */
    static String line(ResidentStrangers.Candidate candidate) {
        VillagerMindContext resident = candidate.resident();
        PersonaTraits nature = PersonaTraits.of(resident.characterId());
        boolean sells = PaidTalk.sells(nature);
        return "Nature: " + resident.displayName() + " role=" + resident.profession()
                + " schedule=" + resident.schedule().toLowerCase(Locale.ROOT)
                + " free=" + yes(!FirstWords.quiet(resident))
                + " talks_of_people=" + yes(nature.level(PersonaTraits.Trait.GOSSIP) != PersonaTraits.Level.VERY_LOW)
                + " sells_talk=" + yes(sells)
                + " sells_confidences=" + yes(sells && PaidTalk.sellsConfidences(nature))
                + " gossip=" + word(nature.level(PersonaTraits.Trait.GOSSIP))
                + " discretion=" + word(nature.level(PersonaTraits.Trait.DISCRETION))
                + " entity=" + candidate.entityId();
    }

    private static String yes(boolean value) {
        return value ? "yes" : "no";
    }

    private static String word(PersonaTraits.Level level) {
        return level.name().toLowerCase(Locale.ROOT);
    }
}
