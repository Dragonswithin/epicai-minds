package ai.epic.minds.runtime.review;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks {@link ConversationJournal} against a temporary directory: ordered JSON Lines that survive
 * a restart as a new private segment, and a symbolically linked directory that receives no
 * transcript, keeps its permissions and is warned of without any dialogue. A fixed clock dates
 * the segments. No server, database or provider is reached.
 */
class ConversationJournalTest {
    @TempDir Path temp;
    final Clock clock = Clock.fixed(Instant.parse("2026-11-21T12:00:00Z"), ZoneOffset.UTC);
    final List<String> warnings = new ArrayList<>();
    final UUID character = UUID.randomUUID(), player = UUID.randomUUID(), conversation = UUID.randomUUID(), turn = UUID.randomUUID();

    ConversationEntry line(String text) {
        return new ConversationEntry(conversation, turn, "player", "resident", "model", character, "Greta", player, null, null, text);
    }

    @Test void restartPreservesBothOrderedLinesAndStartsANewPrivateSegment() throws Exception {
        Path directory = temp.resolve("conversations");
        String sentence = "It’s a \"fine\" day.";
        try (var journal = new ConversationJournal(directory, clock, warnings::add)) {
            journal.accept(new ConversationEntry(conversation, turn, "player", "player", "admitted", character, "Greta", player, null, null, "Hello"));
            journal.accept(line(sentence));
        }
        Path first;
        try (var files = Files.list(directory)) { first = files.findFirst().orElseThrow(); }
        var rows = Files.readAllLines(first).stream().map(s -> JsonParser.parseString(s).getAsJsonObject()).toList();
        assertEquals(List.of("Hello", sentence), rows.stream().map(o -> o.get("text").getAsString()).toList());
        assertEquals(2L, rows.getLast().get("sequence").getAsLong());
        assertEquals(turn.toString(), rows.getFirst().get("turn").getAsString());
        assertEquals(rows.getFirst().get("conversation"), rows.getLast().get("conversation"));
        assertEquals(player.toString(), rows.getFirst().get("player").getAsString());
        assertTrue(first.getFileName().toString().startsWith("2026-11-21-"));
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first)));
        }
        byte[] original = Files.readAllBytes(first);
        try (var journal = new ConversationJournal(directory, clock, warnings::add)) { journal.accept(line("Next run.")); }
        try (var files = Files.list(directory)) { assertEquals(2, files.count()); }
        assertArrayEquals(original, Files.readAllBytes(first));
        assertTrue(warnings.isEmpty());
    }

    @Test void linkedDirectoryGetsNoTranscriptOrChangedPermissionsAndTheWarningContainsNoDialogue() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(temp.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path unrelated = Files.createDirectory(temp.resolve("unrelated"));
        Files.setPosixFilePermissions(unrelated, PosixFilePermissions.fromString("rwxr-x---"));
        Path linked = Files.createSymbolicLink(temp.resolve("conversations"), unrelated);
        try (var journal = new ConversationJournal(linked, clock, warnings::add)) { journal.accept(line("Private remark.")); }
        assertEquals(1, warnings.size());
        assertFalse(warnings.getFirst().contains("Private remark"));
        assertEquals("rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(unrelated)));
        try (var files = Files.list(unrelated)) { assertEquals(0, files.count()); }
    }
}
