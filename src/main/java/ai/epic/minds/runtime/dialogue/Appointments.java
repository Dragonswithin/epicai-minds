package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ConversationRecollection.Meeting;
import com.google.gson.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Meetings a resident and a player agree in a talk (roadmap item 21, appointments; approved by
 * team-lead on 2026-11-15, behind {@code dialogue.appointments}). Every decision is made in code;
 * a model only reports what the two said.
 *
 * <p>The conversation memory request already made at the end of a talk is offered the places the
 * turn's menu named ({@link #placesFor}) and may answer a {@link Meeting}: one of those places and
 * a time of day, morning, noon or afternoon, never dusk or night. {@link #accepted} keeps it only
 * when the place was offered and both it and the time stand in the talk's own lines. It is stored
 * by code as one memory under {@link ai.epic.minds.memory.AppointmentAgreement#TOPIC}, with the player as its counterpart, in a fixed
 * sentence ({@link ai.epic.minds.memory.AppointmentAgreement#line}) that {@link ai.epic.minds.memory.AppointmentAgreement#parse} reads back, so where and when are known to code and
 * never taken from a model's wording again. {@code TurnMemories} keeps it out of every prompt as
 * a memory ({@code TurnMemories.HIDDEN}): it is never passed on and never shown to another player.
 *
 * <p>An appointment is open for {@link ai.epic.minds.memory.AppointmentAgreement#OPEN_FOR}, a game day and the hour after it, and the newest
 * one with a player stands ({@link #open}). While it is open that player's prompt carries it
 * ({@link #reminder}), so the resident knows it agreed to meet them, where and when. A resident
 * holds at most {@link #MOST_OPEN} open with different players: past that it is offered no places
 * to meet at. Pure and stateless.
 */
final class Appointments {
    /** Most players one resident has a meeting open with. */
    static final int MOST_OPEN = 3;
    /** Words a talk may use for each time of day. */
    private static final Map<String, Pattern> SPOKEN = Map.of(
            "morning", Pattern.compile("\\b(?:morning|dawn|sunrise|first light)\\b"),
            "noon", Pattern.compile("\\b(?:noon|midday|mid-day|middle of the day)\\b"),
            "afternoon", Pattern.compile("\\bafternoon\\b"));
    private static final Set<String> SMALL = Set.of("the", "your", "my", "nearest", "village", "of", "a");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{Nd}'’]+");

    private Appointments() {
    }

    /**
     * The places a memory request may set a meeting at: the turn's menu places, or none when the
     * resident already has {@link #MOST_OPEN} meetings open with other players.
     */
    static List<String> placesFor(List<ActorMemoryEntry> recalled, UUID player, List<String> menuPlaces, Instant now) {
        long others = recalled.stream().filter(memory -> agreed(memory, now))
                .map(memory -> memory.counterpart().orElseThrow()).filter(other -> !other.equals(player)).distinct()
                .count();
        return others >= MOST_OPEN ? List.of() : List.copyOf(menuPlaces);
    }

    /**
     * The meeting a reply reported, as it may be kept: its place one of those offered (by that
     * label) and both the place and the time said in the talk; empty otherwise.
     */
    static Optional<Meeting> accepted(Optional<Meeting> reported, List<PublishedDialogue> turns, List<String> places) {
        if (reported.isEmpty() || places.isEmpty()) {
            return Optional.empty();
        }
        Meeting meeting = reported.orElseThrow();
        Optional<String> label = places.stream().filter(place -> place.equalsIgnoreCase(meeting.where())).findFirst();
        if (label.isEmpty()) {
            return Optional.empty();
        }
        String talk = turns.stream().map(turn -> turn.playerLine() + " " + turn.residentText())
                .collect(Collectors.joining(" ")).toLowerCase(Locale.ROOT);
        List<String> named = words(label.orElseThrow()).stream().filter(word -> !SMALL.contains(word)).toList();
        boolean placeSaid = !named.isEmpty() && named.stream().anyMatch(word -> Pattern.compile("\\b"
                + Pattern.quote(word) + "\\b").matcher(talk).find());
        boolean timeSaid = SPOKEN.get(meeting.when()).matcher(talk).find();
        return placeSaid && timeSaid ? Optional.of(new Meeting(label.orElseThrow(), meeting.when())) : Optional.empty();
    }

    /** The meeting open with this player, the newest agreed, if any. */
    static Optional<Meeting> open(List<ActorMemoryEntry> recalled, UUID player, Instant now) {
        return recalled.stream().filter(memory -> agreed(memory, now)
                        && memory.counterpart().filter(player::equals).isPresent())
                .findFirst().flatMap(memory -> ai.epic.minds.memory.AppointmentAgreement.parse(memory.summary()));
    }

    /** What the turn's context says of an open meeting, under {@code you_agreed_to_meet_them}. */
    static JsonObject reminder(Meeting meeting) {
        JsonObject agreed = new JsonObject();
        agreed.addProperty("where", meeting.where());
        agreed.addProperty("when", meeting.when());
        return agreed;
    }

    private static boolean agreed(ActorMemoryEntry memory, Instant now) {
        return memory.topic().filter(ai.epic.minds.memory.AppointmentAgreement.TOPIC::equals).isPresent() && memory.counterpart().isPresent()
                && memory.committedAt().isAfter(now.minus(ai.epic.minds.memory.AppointmentAgreement.OPEN_FOR));
    }

    private static List<String> words(String text) {
        return WORD.matcher(Objects.requireNonNull(text).toLowerCase(Locale.ROOT)).results().map(java.util.regex.MatchResult::group).toList();
    }
}
