package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Decides whether a player's line, a player's right-click or a resident's first word may start or
 * continue a conversation, and sets up the new one when it may: the one place a {@link DialogueSession}
 * and its {@link Gathering} come into being.
 *
 * <p>In order it checks the target Core and Villagers can still name ({@link DialogueEvidence#capture}),
 * the spend caps before anything is recalled (a day's or month's cap also ends the player's open talk;
 * a rate cap leaves it open), a voiced encounter between two residents (joined only by the player's own
 * click, and only while it has room), a changed resident or a turn to another one (the old session is
 * retired first through {@link PlayerDialogueService#retire}), and for a new session the resident's
 * capacity, its farewell, the service's session cap, the character binding and the hold
 * ({@link ConversationHolds}: brief for a first word, refused busy or leaving without asking a model).
 * Every refusal is a stable {@code dialogue_} or {@code spend_} code.
 *
 * <p>It owns no state: the session and gathering maps are {@link PlayerDialogueService}'s, passed in
 * by reference, and {@link #admit} runs under that service's monitor on the server thread. A binding or
 * hold taken for a conversation that is then refused is released here before returning.
 *
 * <p>{@link #talks} and {@link #room} read the same books for {@link ReplyDiagnosis} and take the
 * monitor themselves; they ask nobody and change nothing. {@link #noRoom} is the one rule for room,
 * so what an explanation says of it is what an admission does.
 */
final class ConversationAdmission {
    /** A session, or the reason there is none. */
    record Admission(DialogueSession session, String refusal) {
        static Admission refused(String reason) {
            return new Admission(null, reason);
        }
    }

    private final PlayerDialogueService service;
    private final ActorMindService minds;
    private final DialogueEvidence evidence;
    private final ConversationHolds holds;
    private final PlayerDialogueSettings settings;
    private final Map<UUID, DialogueSession> sessions;
    private final Map<UUID, Gathering> actors;
    private final Supplier<EncounterConversations> encounters;
    private final IntSupplier pendingTurns;

    /** @param pendingTurns the service's count of turns under way, read under its monitor */
    ConversationAdmission(PlayerDialogueService service, ActorMindService minds, DialogueEvidence evidence,
            ConversationHolds holds, PlayerDialogueSettings settings, Map<UUID, DialogueSession> sessions,
            Map<UUID, Gathering> actors, Supplier<EncounterConversations> encounters, IntSupplier pendingTurns) {
        this.service = Objects.requireNonNull(service, "service");
        this.minds = Objects.requireNonNull(minds, "minds");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.holds = Objects.requireNonNull(holds, "holds");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.actors = Objects.requireNonNull(actors, "actors");
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.pendingTurns = Objects.requireNonNull(pendingTurns, "pendingTurns");
    }

    /** How many players are in conversations on the server, and how many turns are under way. */
    record Talks(int open, int pendingTurns) {
    }

    Talks talks() {
        synchronized (service) {
            return new Talks(sessions.size(), pendingTurns.getAsInt());
        }
    }

    /**
     * What the books say of a further line from a player to a resident.
     *
     * @param withResident how many players are in conversation with the resident
     * @param open whether this player has opened a conversation with it, so that their chat reaches it
     * @param awaiting whether an earlier line of this player's is still being answered, by any resident
     * @param refusal why a new conversation would find no room; empty when it would, or when they talk already
     */
    record Room(int withResident, boolean open, boolean awaiting, Optional<String> refusal) {
    }

    Room room(UUID playerId, UUID actorId, UUID characterId) {
        synchronized (service) {
            DialogueSession own = sessions.get(playerId);
            boolean together = own != null && own.target.actorId().equals(actorId);
            Gathering gathering = actors.get(actorId);
            // A conversation with somebody else is retired before a new one is counted.
            int others = sessions.size() - (own == null ? 0 : 1);
            return new Room(gathering == null ? 0 : gathering.members.size(), together && own.explicitlyOpened,
                    own != null && own.pending != null,
                    together ? Optional.empty() : noRoom(actorId, characterId, others));
        }
    }

    /**
     * Why a new conversation with this character finds no room; empty when it does.
     *
     * @param open how many conversations stay open beside the new one
     */
    private Optional<String> noRoom(UUID actorId, UUID characterId, int open) {
        Gathering gathering = actors.get(actorId);
        if (gathering != null && (gathering.members.size() >= settings.maxPlayersPerResident()
                || !characterId.equals(gathering.binding.memoryIdentity()))) {
            return Optional.of("dialogue_actor_in_use");
        }
        if (gathering != null && gathering.ending != null) {
            return Optional.of("dialogue_resident_leaving"); // It is taking its leave (ResidentFarewell).
        }
        return open >= settings.maxSessions() ? Optional.of("dialogue_session_capacity") : Optional.empty();
    }

    /**
     * The session a line, click or first word is for: the player's open one when the target is unchanged,
     * else a new one, with any other the player had retired first; or why there is none.
     *
     * @param session the player's open session, or null
     * @param firstWord a resident's own first word: a new conversation asks only a brief hold
     * @param click the player's own right-click, the only way into a voiced encounter
     * @param named a target already captured by the caller, or null to capture it here
     */
    Admission admit(UUID playerId, UUID entityId, DialogueSession session, boolean firstWord, boolean click,
                    DialogueTarget named) {
        boolean open = session != null && session.target.entityId().equals(entityId);
        DialogueTarget target = named != null ? named : evidence.capture(playerId, entityId, open);
        if (target == null) {
            return Admission.refused("dialogue_target_unavailable");
        }
        Optional<String> capped = evidence.spendRefusal(playerId, target.actorId());
        if (capped.isPresent()) {
            if (session != null && !capped.orElseThrow().endsWith("_rate")) {
                service.end(playerId, "spend_capped");
            }
            return Admission.refused(capped.orElseThrow());
        }
        var meeting = !open ? encounters.get().meeting(target) : Optional.<ai.epic.minds.runtime.village.VoicedEncounter>empty();
        if (meeting.isPresent() && (!click || encounters.get().full(meeting.orElseThrow(), playerId, settings.maxPlayersPerResident()))) {
            return Admission.refused("dialogue_encounter_requires_join");
        }
        if (session != null && !session.target.equals(target)) {
            if (session.explicitlyOpened && session.target.entityId().equals(entityId)) {
                // A rebound or renamed body is no longer the private audience the player selected.
                service.retire(session, "resident_changed", null);
                return Admission.refused("dialogue_resident_changed");
            }
            try {
                boolean sameEncounter = session.encounter != null && meeting.isPresent()
                        && session.encounter.join().matches(playerId, meeting.orElseThrow().encounter());
                service.retire(session, sameEncounter ? "changed_encounter_speaker" : "turned_to_another", null);
            } catch (RuntimeException failure) {
                return Admission.refused("dialogue_session_cleanup_failed");
            }
            session = null;
        }
        if (session == null) {
            Optional<String> noRoom = noRoom(target.actorId(), target.characterId(), sessions.size());
            if (noRoom.isPresent()) {
                return Admission.refused(noRoom.orElseThrow());
            }
            Gathering gathering = actors.get(target.actorId());
            EncounterConversations.Membership joined = null;
            if (meeting.isPresent() && gathering != null && gathering.members.stream().anyMatch(member -> member.encounter == null)) {
                return Admission.refused("dialogue_actor_in_use");
            }
            Binding binding = gathering == null ? evidence.bind(target) : gathering.binding;
            if (binding == null) { return Admission.refused("dialogue_binding_unavailable"); }
            if (meeting.isPresent()) {
                joined = encounters.get().enter(target, meeting.orElseThrow()).orElse(null);
                if (joined == null) {
                    if (gathering == null) { minds.unbind(binding); }
                    return Admission.refused("dialogue_encounter_ended");
                }
            }
            if (gathering == null) {
                ConversationHolds.Hold hold = joined != null ? holds.ownedByEncounter(target)
                        : firstWord ? holds.openBriefly(target) : holds.open(target);
                if (firstWord && hold.invitationStanding().isEmpty()) {
                    hold.release();
                    minds.unbind(binding);
                    return Admission.refused("dialogue_resident_busy");
                }
                if (hold.busy() || hold.leftFor().isPresent()) {
                    // It would walk out of reach before it could answer: say so instead of asking a model.
                    minds.unbind(binding);
                    return Admission.refused(hold.leftFor().map(reason -> "dialogue_resident_left_" + reason)
                            .orElse("dialogue_resident_busy"));
                }
                gathering = new Gathering(target.actorId(), binding, hold);
                actors.put(target.actorId(), gathering);
            }
            // A player who joins a conversation already under way shares its binding, hold and turns.
            if (!firstWord && gathering.hold.brief()) {
                // It was only a first word's brief hold; a second player's own conversation is held as any other.
                gathering.hold.lengthen();
            }
            session = new DialogueSession(target, gathering);
            session.encounter = joined;
            evidence.observePosition(session);
            gathering.members.add(session);
            sessions.put(playerId, session);
        }
        return new Admission(session, null);
    }
}
