package ai.epic.minds.memory;

import ai.epic.minds.memory.ConversationRecollection.Meeting;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Exact code-written agreement, separate from proof that its physical walk was accepted or completed. */
public record AppointmentAgreement(UUID sourceId, UUID actorId, UUID characterId, UUID playerId,
                                   Meeting meeting, Instant at) {
    public static final String TOPIC = "appointment";
    public static final Duration OPEN_FOR = Duration.ofMinutes(21);
    private static final Map<String,String> SAID = Map.of("morning","in the morning","noon","at noon",
            "afternoon","in the afternoon");
    private static final Pattern LINE = Pattern.compile("^We agreed to meet at (.{1,"+Meeting.MAX_WHERE_CHARACTERS
            +"}) (in the morning|at noon|in the afternoon)\\.$");
    public AppointmentAgreement {
        Objects.requireNonNull(sourceId); Objects.requireNonNull(actorId); Objects.requireNonNull(characterId);
        Objects.requireNonNull(playerId); Objects.requireNonNull(meeting); Objects.requireNonNull(at);
    }
    public static String line(Meeting meeting) {
        return "We agreed to meet at "+meeting.where()+" "+SAID.get(meeting.when())+".";
    }
    public static Optional<Meeting> parse(String line) {
        var matched=LINE.matcher(line);
        if(!matched.matches()) return Optional.empty();
        String when=SAID.entrySet().stream().filter(entry->entry.getValue().equals(matched.group(2)))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        return Optional.of(new Meeting(matched.group(1),when));
    }
    /** Only this exact accepted published memory creates an intent; legacy prose is never backfilled. */
    static Optional<AppointmentAgreement> from(ActorMemoryEntry entry) {
        if(entry.source().kind()!=ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY
                || entry.topic().filter(TOPIC::equals).isEmpty() || entry.counterpart().isEmpty()) return Optional.empty();
        return parse(entry.summary()).map(meeting->new AppointmentAgreement(entry.source().sourceId(),entry.actorId(),
                entry.memoryIdentity(),entry.counterpart().orElseThrow(),meeting,entry.source().occurredAt()));
    }
}
