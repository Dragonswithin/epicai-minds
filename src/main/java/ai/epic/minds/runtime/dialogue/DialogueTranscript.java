package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.review.ConversationEntry;
import java.util.UUID;
import java.util.function.Consumer;

/** Records admitted speech and outcomes at their publication boundaries while a gathering is current. */
final class DialogueTranscript {
    Consumer<ConversationEntry> sink = ignored -> { };

    void line(DialogueSession session, DialogueSession.Turn turn, String event, String source, String text) {
        DialogueTarget target = session.target;
        UUID conversation = session.encounter == null ? session.gathering.conversationId : session.encounter.join().encounter();
        String type = turn == null ? "local" : !turn.unasked ? "player" : turn.firstWord ? "invitation" : "farewell";
        sink.accept(new ConversationEntry(conversation, turn == null ? null : turn.id, type, event, source, target.characterId(), target.residentName(),
                target.playerId(), null, null, text));
    }
}
