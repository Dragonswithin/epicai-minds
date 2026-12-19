package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.runtime.review.ConversationEntry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of what {@link DialogueTranscript} hands the operator's conversation journal and of
 * {@link ConversationPacing#finishAccount}, which removes a bare echo of the act a visitor just
 * reported. The words recorded are the words delivered to the player, with their source, never the
 * model's unadjusted reply. Uses {@link DialoguePriceFreshnessTest.Fixture}; no server, provider or
 * file is reached.
 */
class DialogueTranscriptTest {
    @Test void anOpeningEchoOfTheReportedActLeavesTheResidentsOwnAnswerInChatAndTheJournal() {
        var f = new DialoguePriceFreshnessTest.Fixture();
        var rows = new ArrayList<ConversationEntry>();
        f.service.recordConversations(rows::add);
        f.service.open(f.player, f.entity);
        f.ask("I finally mended the rip in this old coat.");
        String answer = "Good, a coat that holds the weather is worth keeping. Mind the desert wind, it dries everything out quick.";
        f.reply("Mended it, have you? " + answer);
        assertEquals(answer, f.sent.getLast());
        assertEquals(answer, rows.getLast().text());
        assertEquals("adjusted", rows.getLast().source());
    }

    @Test void clarificationUncertaintyAndStandaloneQuestionsKeepTheirOriginalWords() {
        String report = "I finally built the bridge.";
        var player = java.util.UUID.randomUUID();
        String kept = "How did you build it? Must have taken ages.";
        assertEquals(kept, ConversationPacing.finishAccount(List.of(), player, report, kept));
        kept = "Built the tower, did you? That takes some doing.";
        assertEquals(kept, ConversationPacing.finishAccount(List.of(), player, report, kept));
        kept = "Built it, did you? That takes some doing.";
        assertEquals(kept, ConversationPacing.finishAccount(List.of(), player, "I built nothing today.", kept));
        assertEquals("Built it, did you?", ConversationPacing.finishAccount(List.of(), player, report, "Built it, did you?"));
        assertEquals("That takes some doing.", ConversationPacing.finishAccount(List.of(), player, report, kept));
    }

    @Test void onlyAnUnpricedPhraseTheVisitorActuallyReportedCanBeRemoved() {
        var player = java.util.UUID.randomUUID();
        String report = "I made a little notebook for the road.";
        String answer = "What's written in it so far?";
        assertEquals(answer, ConversationPacing.finishAccount(List.of(), player, report,
                "A notebook for the road, is it? " + answer));
        String different = "A notebook for a friend, is it? " + answer;
        assertEquals(different, ConversationPacing.finishAccount(List.of(), player, report, different));
        String price = "Two emeralds, is it? That's all I can take.";
        assertEquals(price, ConversationPacing.finishAccount(List.of(), player, "I offered two emeralds.", price));
    }

    @Test void capturesFilteredInputFinalWordsAndFailureWithNoInventedReply() {
        var f = new DialoguePriceFreshnessTest.Fixture();
        var rows = new ArrayList<ConversationEntry>();
        f.service.recordConversations(rows::add);
        f.service.open(f.player, f.entity);
        f.rabbitBarter();
        f.ask("Would you take two bread for one rabbit?\u2603");
        f.reply("Rabbits won't get you bread from me.");
        assertEquals(List.of("player", "resident"), rows.stream().map(ConversationEntry::event).toList());
        assertEquals("Would you take two bread for one rabbit?", rows.getFirst().text());
        assertEquals(f.sent.getLast(), rows.getLast().text());
        assertEquals("adjusted", rows.getLast().source());
        assertEquals(f.requests.getFirst().requestId(), rows.getLast().turn());
        var second = f.ask("Hello again.");
        f.generated.completeExceptionally(new IllegalStateException("sensitive detail"));
        f.drain();
        assertEquals(List.of("player", "resident", "player", "unpublished"), rows.stream().map(ConversationEntry::event).toList());
        assertEquals(second.join().reason(), rows.getLast().source());
        assertNull(rows.getLast().text());
        assertEquals(f.requests.getLast().requestId(), rows.getLast().turn());
        assertNotEquals(rows.getFirst().turn(), rows.getLast().turn());
        assertEquals(rows.getFirst().conversation(), rows.getLast().conversation());
    }
}
