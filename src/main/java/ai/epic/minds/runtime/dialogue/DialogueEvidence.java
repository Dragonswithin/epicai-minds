package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The live facts a conversation depends on, each read so that a failure is never taken for
 * permission.
 *
 * <p>{@link PlayerDialogueService} asks these of its {@link PlayerDialoguePort} and of
 * {@link ActorMindService} when a conversation is admitted, before a prompt is made, and at every
 * sweep. Each answer is the cautious one when a read throws or comes back incomplete: no
 * participants, no binding, nobody listening, a resident that no longer matches. Two reads lean
 * the other way on purpose. A failed read of the spend caps refuses nothing, because admission
 * still decides when the request is made; and an unknown presence ends nothing, because a
 * conversation should not be lost to one bad read. Nobody listening is the cautious answer
 * because a reply is shown only to the listeners named for it. This owner keeps no state; it is
 * called on the server thread under the service's monitor.
 */
final class DialogueEvidence {
    private final ActorMindService minds;
    private final PlayerDialoguePort port;

    DialogueEvidence(ActorMindService minds, PlayerDialoguePort port) {
        this.minds = Objects.requireNonNull(minds, "minds");
        this.port = Objects.requireNonNull(port, "port");
    }

    /** Elapsed server ticks from the intentional click. Signed Paper tick wrap preserves the interval. */
    long openingTicks(DialogueSession session) {
        var now = port.currentServerTick();
        if (session.clickedAtTick.isPresent() && now.isPresent()) {
            return Integer.toUnsignedLong(now.getAsInt() - session.clickedAtTick.getAsInt());
        }
        return session.idleTicks;
    }

    /** The character binding for a captured target; null when there is none or it names another character. */
    Binding bind(DialogueTarget target) {
        try {
            ApiResult<Binding> result = minds.bind(target.actorId());
            if (result == null || !result.succeeded() || result.value().isEmpty()) {
                return null;
            }
            Binding binding = result.value().orElseThrow();
            if (!target.actorId().equals(binding.actorId())
                    || !target.characterId().equals(binding.memoryIdentity())) {
                minds.unbind(binding);
                return null;
            }
            return binding;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /** The cap that refuses this player or actor a turn now; a failed read refuses nothing here. */
    Optional<String> spendRefusal(UUID playerId, UUID actorId) {
        try {
            return Objects.requireNonNull(minds.spendRefusal(playerId, actorId), "spend refusal");
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    /**
     * Captures the participants, or null. {@code open} asks for an open conversation's capture,
     * which does not need the resident to see the player.
     */
    DialogueTarget capture(UUID playerId, UUID entityId, boolean open) {
        try {
            ApiResult<DialogueTarget> result = open ? port.captureOpen(playerId, entityId)
                    : port.capture(playerId, entityId);
            if (result == null || !result.succeeded() || result.value().isEmpty()) {
                return null;
            }
            DialogueTarget target = result.value().orElseThrow();
            return playerId.equals(target.playerId()) && entityId.equals(target.entityId()) ? target : null;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /** Captures the participants of a turn whose resident heard the line and was then carried on, or null. */
    DialogueTarget captureHeard(DialogueTarget expected) {
        try {
            ApiResult<DialogueTarget> result = port.captureHeard(expected.playerId(), expected.entityId());
            return result != null && result.succeeded() ? result.value().orElse(null) : null;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    /** A fresh read of the session's resident, present only while it is still the character talked with. */
    Optional<VillagerMindContext> resident(DialogueSession session) {
        try {
            ApiResult<VillagerMindContext> captured = minds.captureResident(session.binding);
            if (captured == null || !captured.succeeded() || captured.value().isEmpty()) {
                return Optional.empty();
            }
            VillagerMindContext resident = captured.value().orElseThrow();
            return session.target.actorId().equals(resident.actorId())
                    && session.target.characterId().equals(resident.characterId())
                    && session.target.residentName().equals(resident.displayName())
                    && minds.isCurrent(session.binding) ? Optional.of(resident) : Optional.empty();
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }

    /** Saves the last usable in-range position. Failure to obtain an optional sample cannot
     * undo admission, strand a held resident, or erase a prior position. */
    void observePosition(DialogueSession session) {
        try {
            var position = port.playerPosition(session.target.playerId());
            if (position.isPresent()) {
                session.lastPresentPlayer = position;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // The ordinary presence check still owns the session.
        }
    }

    /** Whether the conversation can continue; unknown when the read fails. */
    PlayerDialoguePort.Presence presence(DialogueSession session) {
        try {
            PlayerDialoguePort.Presence result = Objects.requireNonNull(port.presence(session.target), "presence");
            if (result == PlayerDialoguePort.Presence.PRESENT) {
                observePosition(session);
            } else if (result == PlayerDialoguePort.Presence.OUT_OF_RANGE && session.lastPresentPlayer.isPresent()
                    && !port.residentWithin(session.target, session.lastPresentPlayer.orElseThrow())) {
                return PlayerDialoguePort.Presence.RESIDENT_LEFT_RANGE;
            }
            return result;
        } catch (RuntimeException failure) {
            return PlayerDialoguePort.Presence.UNKNOWN;
        }
    }

    /** A fresh read retires the token on confirmed absence or replacement; a failed read does not. */
    boolean residentGone(DialogueSession session) {
        try {
            minds.captureResident(session.binding);
        } catch (RuntimeException failure) {
            // Unknown evidence leaves the current token standing.
        }
        return !minds.isCurrent(session.binding);
    }

    /** The other players in hearing of this conversation now, never the speaker; nobody when that cannot be read. */
    List<UUID> listeners(DialogueTarget target) {
        try {
            List<UUID> listeners = port.listeners(target);
            return listeners == null ? List.of()
                    : listeners.stream().filter(other -> !other.equals(target.playerId())).distinct().toList();
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }
}
