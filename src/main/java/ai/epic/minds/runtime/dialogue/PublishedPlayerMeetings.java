package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PlayerMeeting;
import ai.epic.minds.runtime.DetachedMind;
import java.util.function.BooleanSupplier;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** UUID-only recognition at successful publication; no prose, provider call or overhearer identity. */
final class PublishedPlayerMeetings {
    private PublishedPlayerMeetings() { }

    static void begin(DetachedMind memory, UUID character, UUID publication,
                      CompletableFuture<DialogueTurnResult> result) {
        if (memory == null) {
            return;
        }
        memory.beginMeeting(character, publication);
        result.whenComplete((reply, failure) -> {
            if (failure != null || reply == null || reply.receipt().isEmpty()) {
                memory.incompleteMeetings(character);
            }
        });
    }

    static void record(DetachedMind memory, PublishedDialogue published, BooleanSupplier permitted) {
        if (memory == null || !published.playerSpoke()) {
            return; // Only an actual player turn began meeting evidence.
        }
        try {
            if (permitted.getAsBoolean()) {
                memory.rememberMeeting(new PlayerMeeting(published.turnId(), published.actorId(), published.characterId(),
                        published.playerId(), published.publishedAt()));
                return;
            }
        } catch (RuntimeException failure) {
            // Publication already happened; storage/permission failure cannot undo it.
        }
        // An admitted player turn that cannot be recorded cannot establish complete meeting evidence.
        memory.incompleteMeetings(published.characterId());
    }
}
