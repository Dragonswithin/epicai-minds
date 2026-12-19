package ai.epic.minds.runtime.review;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Ordered, private JSON Lines under the instance's data folder. Only the writer touches files. */
public final class ConversationJournal implements Consumer<ConversationEntry>, AutoCloseable {
    private static final Gson JSON = new Gson();
    private final Path directory;
    private final Clock clock;
    private final Consumer<String> warning;
    private final UUID run = UUID.randomUUID();
    private final ThreadPoolExecutor writer;
    private long sequence;
    private FileChannel file;
    private LocalDate day;

    public ConversationJournal(Path directory, Clock clock, Consumer<String> warning) {
        this.directory = directory;
        this.clock = clock;
        this.warning = warning;
        writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4096),
                Thread.ofPlatform().daemon().name("Minds-conversation-journal").factory(), (task, executor) -> {
                    // Backpressure keeps a burst in speaking order and bounds how many private lines can wait in memory.
                    boolean interrupted = false;
                    for (;;) {
                        try {
                            executor.getQueue().put(task);
                            break;
                        } catch (InterruptedException failure) { interrupted = true; }
                    }
                    if (interrupted) { Thread.currentThread().interrupt(); }
                });
    }

    @Override public synchronized void accept(ConversationEntry entry) {
        if (writer.isShutdown()) {
            warning.accept("Conversation journal received an event after shutdown.");
            return;
        }
        Instant at = clock.instant();
        long index = ++sequence;
        writer.execute(() -> append(at, index, entry));
    }

    private void append(Instant at, long index, ConversationEntry entry) {
        try {
            LocalDate today = at.atZone(ZoneOffset.UTC).toLocalDate();
            if (file == null || !today.equals(day)) {
                closeFile();
                boolean posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
                if (posix) {
                    Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                    var view = Files.getFileAttributeView(directory, java.nio.file.attribute.PosixFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (!view.readAttributes().isDirectory()) {
                        throw new IOException("Expected an instance transcript directory.");
                    }
                    view.setPermissions(PosixFilePermissions.fromString("rwx------"));
                } else {
                    Files.createDirectories(directory);
                    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Expected an instance transcript directory.");
                    }
                }
                // A fresh segment on restart or after a failed write keeps a torn tail away from new records.
                Path segment = directory.resolve(today + "-" + run + "-" + index + ".jsonl");
                var options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                file = posix ? FileChannel.open(segment, options, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------"))) : FileChannel.open(segment, options);
                day = today;
            }
            JsonObject record = JSON.toJsonTree(entry).getAsJsonObject();
            record.addProperty("version", 1);
            record.addProperty("run", run.toString());
            record.addProperty("sequence", index);
            record.addProperty("at", at.toString());
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(JSON.toJson(record) + "\n");
            while (bytes.hasRemaining()) { file.write(bytes); }
            file.force(false);
        } catch (IOException | RuntimeException failure) {
            closeFile();
            warning.accept("Conversation journal could not save record " + run + "/" + index
                    + " (" + failure.getClass().getSimpleName() + "). Check the instance data directory.");
        }
    }

    private void closeFile() {
        if (file != null) {
            try { file.close(); } catch (IOException failure) { warning.accept("Conversation journal file close failed."); }
            file = null;
        }
    }

    @Override public synchronized void close() {
        writer.shutdown();
        boolean interrupted = false;
        while (!writer.isTerminated()) {
            try { writer.awaitTermination(1, TimeUnit.SECONDS); }
            catch (InterruptedException failure) { interrupted = true; }
        }
        closeFile();
        if (interrupted) { Thread.currentThread().interrupt(); }
    }
}
