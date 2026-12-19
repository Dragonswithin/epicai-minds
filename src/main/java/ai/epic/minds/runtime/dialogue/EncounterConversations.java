package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.minds.runtime.village.VoicedEncounter;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Bridges a player’s deliberate dialogue click into an existing, publicly voiced resident encounter.
 * Villagers owns both physical holds and issues one membership per player. The dialogue service owns
 * this map under its monitor. All provider calls and ambient handoffs occur on the server thread.
 * When an addressee changes within the original pair, the same membership survives the change of voice.
 */
public final class EncounterConversations {
    private final Supplier<Optional<ResidentEncounterPort.Participation>> ports;
    private final BiFunction<UUID, UUID, Optional<VoicedEncounter>> voiced;
    private final Consumer<UUID> handoff;
    private final Map<UUID, Membership> players = new HashMap<>();

    public EncounterConversations(Supplier<Optional<ResidentEncounterPort.Participation>> ports,
            BiFunction<UUID, UUID, Optional<VoicedEncounter>> voiced, Consumer<UUID> handoff) {
        this.ports = ports;
        this.voiced = voiced;
        this.handoff = handoff;
    }

    static EncounterConversations none() {
        return new EncounterConversations(Optional::empty, (actor, character) -> Optional.empty(), id -> { });
    }

    Optional<VoicedEncounter> meeting(DialogueTarget clicked) {
        for (Membership member : players.values()) {
            if (member.voiced.companion(clicked.actorId(), clicked.characterId()).isPresent()) {
                return Optional.of(member.voiced);
            }
        }
        return ports.get().isPresent() ? voiced.apply(clicked.actorId(), clicked.characterId()) : Optional.empty();
    }

    boolean containsActor(UUID actor) {
        return players.values().stream().anyMatch(member -> member.join.firstActor().equals(actor)
                || member.join.secondActor().equals(actor));
    }

    boolean full(VoicedEncounter meeting, UUID player, int limit) {
        return players.values().stream().filter(member -> !member.join.player().equals(player)
                && member.join.encounter().equals(meeting.encounter().id())).count() >= limit;
    }

    Optional<Membership> enter(DialogueTarget target, VoicedEncounter meeting) {
        var owner = ports.get();
        if (owner.isEmpty()) { return Optional.empty(); }
        Membership previous = players.get(target.playerId());
        if (previous != null) {
            return previous.join.matches(target.playerId(), meeting.encounter()) && previous.current(0)
                    ? Optional.of(previous) : Optional.empty();
        }
        var port = owner.orElseThrow();
        var accepted = port.join(meeting.encounter(), target.actorId(), target.playerId(), ConversationHolds.REQUEST_TICKS);
        if (accepted.isEmpty() || !accepted.orElseThrow().matches(target.playerId(), meeting.encounter())) {
            return Optional.empty();
        }
        var member = new Membership(meeting, port, accepted.orElseThrow());
        players.put(target.playerId(), member);
        handoff.accept(meeting.encounter().id());
        return Optional.of(member);
    }

    void leave(UUID player, Consumer<Runnable> release) {
        Membership member = players.remove(player);
        if (member != null) { release.accept(() -> member.port.leave(member.join)); }
    }

    /** An original owner token. A changed encounter, participant, or actor never acquires its old history. */
    record Membership(VoicedEncounter voiced, ResidentEncounterPort.Participation port, ResidentEncounterPort.Join join) {
        boolean current(int renewTicks) {
            return port.joined(join, renewTicks);
        }
        Optional<String> companion(DialogueTarget target) {
            return voiced.companion(target.actorId(), target.characterId());
        }
    }
}
