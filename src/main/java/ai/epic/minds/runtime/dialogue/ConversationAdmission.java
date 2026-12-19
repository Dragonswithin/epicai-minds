package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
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
 * by reference, and every call runs under that service's monitor on the server thread. A binding or
 * hold taken for a conversation that is then refused is released here before returning.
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

    ConversationAdmission(PlayerDialogueService service, ActorMindService minds, DialogueEvidence evidence,
            ConversationHolds holds, PlayerDialogueSettings settings, Map<UUID, DialogueSession> sessions,
            Map<UUID, Gathering> actors, Supplier<EncounterConversations> encounters) {
        this.service = Objects.requireNonNull(service, "service");
        this.minds = Objects.requireNonNull(minds, "minds");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.holds = Objects.requireNonNull(holds, "holds");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.actors = Objects.requireNonNull(actors, "actors");
        this.encounters = Objects.requireNonNull(encounters, "encounters");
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
            Gathering gathering = actors.get(target.actorId());
            if (gathering != null && (gathering.members.size() >= settings.maxPlayersPerResident()
                    || !target.characterId().equals(gathering.binding.memoryIdentity()))) {
                return Admission.refused("dialogue_actor_in_use");
            }
            if (gathering != null && gathering.ending != null) {
                return Admission.refused("dialogue_resident_leaving"); // It is taking its leave (ResidentFarewell).
            }
            if (sessions.size() >= settings.maxSessions()) {
                return Admission.refused("dialogue_session_capacity");
            }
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
