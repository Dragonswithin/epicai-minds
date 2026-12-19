package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.NameKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Turns a conversation that has ended, or a long stretch of one, into the few things its
 * character will remember of it.
 *
 * <p>{@link PlayerDialogueService} hands over the published turns no request has read yet when
 * a conversation retires, and earlier whenever {@link #dueFor} says a talk has run long. One model
 * request ({@link ConversationMemoryPrompt}) reads those turns and answers with at most
 * {@link ConversationMemory#MAX_PER_CONVERSATION} recollections; each is committed as a durable
 * memory of that character, marked with the player it was with, its topic and whether it was told
 * in confidence. A model can recall the terms of a gift, but direct claims of receiving named
 * goods belong to the separate completed-exchange history. The registry names used to recognize
 * these claims are an immutable snapshot taken at installation on the server thread.
 * This replaces a copied excerpt for every turn: one request for a conversation
 * instead of one for each line, and a memory that keeps what was said. The request is also told
 * what the character already remembers of the player, so a talk that goes over old ground adds
 * nothing twice.
 *
 * <p>The same request says what the character now thinks of the player. An opinion that differs
 * from the one it held is stored as one more memory of that player, under the topic
 * {@link ConversationRecollection#OPINION}; the newest such memory is the character's view of the
 * player from then on. An unchanged or empty opinion stores nothing.
 *
 * <p>And it says what name the player gave for themselves, which is how a resident comes to
 * know a player as anything at all (no nametag). A name that
 * {@link ConversationMemoryPrompt#accepted(String, List, String)} found in the player's own words
 * and that differs from the one the character knew is stored as one more memory of that player,
 * under the topic {@link ConversationRecollection#NAME}; the newest such memory is what the
 * character knows the player as. A name it already knows is not stored again: storage keeps the
 * newest name a player gave whatever is remembered of that player afterwards.
 *
 * <p>And it says what the character now thinks of anybody else the player talked about by name.
 * Each view that {@link ConversationMemoryPrompt#accepted(String, List, String, Optional)} kept
 * is stored as a memory under the topic {@link ConversationRecollection#REPUTE}, with
 * {@link NameKey#id} of the name as its counterpart, so that it is a view of whoever goes by
 * that name; the stored sentence always holds the name. This is how one player turns a resident
 * against another by talk, and the one talked about meets it in
 * {@link TurnMemories#heardOfThem}.
 *
 * <p>What the character told the player about somebody else is not stored as a memory of the
 * player. The caller hands over what the conversation's prompts held of other people
 * ({@link ConversationMemoryPrompt.Known#passedOn}), and
 * {@link ConversationMemoryPrompt#accepted(String, List, String, Optional, List)} drops a memory
 * that only says one of them again, so a thing passed on, let slip or sold does not become talk
 * about whoever heard it.
 *
 * <p>A changed opinion that came with a {@link ConversationRecollection.Regard} stores that too, its
 * word under the topic {@link ConversationRecollection#REGARD}: the bounded value a resident's
 * relations are worked out from ({@link ResidentRelations}), never shown in a prompt. Code moves it
 * one step at most from where the player stood ({@code Known#regard}, neutral when nothing stood),
 * whatever the reply said, and stores nothing when that leaves it where it was.
 *
 * <p>When the request was given older memories of the player to fold ({@link MemoryFold}), what it
 * wrote of the person is stored under {@link ai.epic.minds.memory.ConversationRecollection#ACQUAINTANCE}, with the player as its
 * counterpart and the newest folded memory's time as its source time, which is how far it reaches.
 *
 * <p>A promise made in the talk is one of its memories, under the topic
 * {@link ConversationMemory#PROMISE}, kept only as {@link Dealings#accepted} allows. An open
 * promise the reply reports settled is closed by code: one memory under {@link Dealings#SETTLED},
 * the promise's own words with whether it was kept, whose source id {@link ai.epic.minds.memory.ConversationRecollection#settledPromiseSourceId}
 * makes from the promise's, so it closes that promise and no other (roadmap item 21). A promise
 * of goods reported kept is closed only when {@link PromiseEvidence#backed} finds a completed
 * hand-over of those goods since it was made, read through {@link Receipts} once the reply is in,
 * since the goods may have changed hands during the talk itself; otherwise it stays open.
 *
 * <p>A telling a player paid for leaves a receipt as well ({@link #sold}), written by code the
 * moment the hand-over is reported done, with no model in it: one memory of the character under
 * the topic {@link PaidTalkReceipt#TOPIC} with the buyer as its counterpart, never shown as a memory,
 * from which {@link TurnMemories} later knows what that buyer has already paid to hear. It leaves
 * one operator line, {@code Paid talk receipt: outcome=<kept|failed> character=<uuid>
 * actor=<uuid> player=<uuid>}.
 *
 * <p>Nothing here depends on the conversation still being open. The request is made outside it,
 * charged to the player, the actor and the server, and the memories are written for the character
 * the conversation was captured with, so a talk that ends by distance, by a farewell or
 * by the player leaving is remembered like any other. A request that fails, a reply that is not a
 * list of memories and a memory that speaks as software are dropped and never retried: a
 * conversation nobody could summarize is forgotten rather than invented. Each batch leaves one
 * operator line, {@code Conversation memory: outcome=<kept|nothing|failed> count=<n>
 * opinion=<changed|unchanged|none> name=<learned|kept|none> views=<n> promises=<n> settled=<n>
 * folded=<0|1> [meeting=1] code=<detail> character=<uuid> actor=<uuid> player=<uuid>}, carrying no word that was said:
 * {@code count} is the memories stored, {@code opinion} says whether the character's view of the
 * player was stored anew, stayed as it was, or was never formed, {@code name} whether it learned a
 * name for the player, kept the one it had, or still has none, {@code views} how many views of
 * other people the talk left it, {@code promises} how many of the memories stored are promises,
 * {@code settled} how many open promises it closed, {@code folded} whether it stored a fold, and
 * {@code meeting}, present only then, that it stored a meeting agreed ({@link Appointments}), worded
 * by code under {@link Appointments#TOPIC}.
 *
 * <p>{@link #remember} is called on the server thread, where requests are admitted; the provider
 * and storage results arrive on other threads and need no live state. The returned future
 * completes when the batch's memories are committed or given up, and never fails.
 */
public final class ConversationMemoryWriter {
    /** Unsummarized turns after which a running conversation is summarized without waiting for its end. */
    static final int MAX_TURNS = 12;
    /**
     * Characters of unsummarized speech after which it is, so that a stretch fits one request's
     * input bound even after one more turn of the longest kind; {@link ConversationMemoryPrompt}
     * drops the oldest turns of a stretch that escaping still makes too long.
     */
    static final int MAX_CHARACTERS = 6_000;

    private final BiFunction<LanguageModelRequest, Optional<UUID>, CompletableFuture<LanguageModelResult>> generate;
    private final Commit commit;
    private final Consumer<String> log;
    private final boolean views;
    private final Set<String> itemNames;
    private final Receipts receipts;

    /**
     * Reads a character's memories with one player, among them its completed hand-overs with that player
     * ({@link ai.epic.minds.memory.PlayerDealRecord#asMemory}), off the calling thread.
     */
    @FunctionalInterface
    public interface Receipts {
        CompletableFuture<List<ActorMemoryEntry>> with(UUID characterId, UUID playerId);
    }

    /** Writes one conversation memory durably, off the calling thread. */
    @FunctionalInterface
    public interface Commit {
        CompletableFuture<MemoryWriteResult> remember(UUID actorId, UUID characterId, ActorMemorySource source,
                                                      String summary, UUID counterpart, String topic,
                                                      boolean confidential, Optional<java.util.Set<UUID>> foldedSources);
    }

    /**
     * @param generate submits a request outside any conversation, charged also to the given player
     * @param commit stores one memory for a character without a binding
     * @param log receives one operator line for each batch
     */
    public ConversationMemoryWriter(
            BiFunction<LanguageModelRequest, Optional<UUID>, CompletableFuture<LanguageModelResult>> generate,
            Commit commit, Consumer<String> log) {
        this(generate, commit, log, true);
    }

    /**
     * @param generate submits a request outside any conversation, charged also to the given player
     * @param commit stores one memory for a character without a binding
     * @param log receives one operator line for each batch
     * @param views false when the operator has switched sharing between players off, so that nothing
     *     said of one person is kept as a view of them
     */
    public ConversationMemoryWriter(
            BiFunction<LanguageModelRequest, Optional<UUID>, CompletableFuture<LanguageModelResult>> generate,
            Commit commit, Consumer<String> log, boolean views) {
        this(generate, commit, log, views, Set.of());
    }

    /**
     * @param generate submits the detached request with its player charge
     * @param commit stores accepted summaries for the character
     * @param log receives the per-batch result
     * @param views whether reports about other people can shape the character's opinion of them
     * @param itemNames English item names derived from installed registry keys on the server thread
     */
    public ConversationMemoryWriter(
            BiFunction<LanguageModelRequest, Optional<UUID>, CompletableFuture<LanguageModelResult>> generate,
            Commit commit, Consumer<String> log, boolean views, Set<String> itemNames) {
        this(generate, commit, log, views, itemNames, (character, player) -> CompletableFuture.completedFuture(List.of()));
    }

    /**
     * As the five-argument constructor, with where a promise of goods reported kept looks for its receipt
     * ({@link PromiseEvidence}).
     *
     * @param receipts reads the character's memories with the player, completed hand-overs among them
     */
    public ConversationMemoryWriter(
            BiFunction<LanguageModelRequest, Optional<UUID>, CompletableFuture<LanguageModelResult>> generate,
            Commit commit, Consumer<String> log, boolean views, Set<String> itemNames, Receipts receipts) {
        this.receipts = Objects.requireNonNull(receipts, "receipts");
        this.itemNames = Set.copyOf(itemNames);
        this.generate = Objects.requireNonNull(generate, "generate");
        this.commit = Objects.requireNonNull(commit, "commit");
        this.log = Objects.requireNonNull(log, "log");
        this.views = views;
    }

    /** Whether this many unsummarized turns, holding this much speech, should be summarized now. */
    public static boolean dueFor(int turns, int characters) {
        return turns >= MAX_TURNS || characters >= MAX_CHARACTERS;
    }

    /**
     * Has these turns remembered. Server thread.
     *
     * @param target the conversation's resident and player, as captured while it was open
     * @param turns the published turns not yet summarized, oldest first
     * @param known what the character held of this player, and of those they may name, before
     * @return completes when their memories are committed or given up; already complete for no turns
     */
    public CompletableFuture<Void> remember(DialogueTarget target, List<PublishedDialogue> turns,
                                            ConversationMemoryPrompt.Known known) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(known, "known");
        List<PublishedDialogue> batch = List.copyOf(turns);
        if (batch.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Held held = new Held(known.opinion().map(String::strip).orElse(""), known.name().map(String::strip).orElse(""),
                known);
        CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            LanguageModelRequest request = ConversationMemoryPrompt.request(target, batch, known);
            Objects.requireNonNull(generate.apply(request, Optional.of(target.playerId())), "generate")
                    .whenComplete((result, failure) -> written(target, batch, held, result, failure, done));
        } catch (RuntimeException failure) {
            line("failed", 0, held.opinionWord(), held.nameWord(), 0, "request_failed", target);
            done.complete(null);
        }
        return done;
    }

    /** As the three-argument {@link #remember}, for a character with no views of anyone the player might name. */
    public CompletableFuture<Void> remember(DialogueTarget target, List<PublishedDialogue> turns,
                                            List<String> alreadyRemembered, Optional<String> opinionSoFar,
                                            Optional<String> knownAs) {
        return remember(target, turns, new ConversationMemoryPrompt.Known(alreadyRemembered, opinionSoFar, knownAs,
                Map.of(), Optional.empty()));
    }

    /** As the three-argument {@link #remember}, for a player who had given the character no name. */
    public CompletableFuture<Void> remember(DialogueTarget target, List<PublishedDialogue> turns,
                                            List<String> alreadyRemembered, Optional<String> opinionSoFar) {
        return remember(target, turns, alreadyRemembered, opinionSoFar, Optional.empty());
    }

    /**
     * Keeps a telling a player has paid for beyond its conversation: one receipt among the
     * character's memories, with the buyer as its counterpart ({@link ai.epic.minds.memory.PaidTalkReceipt#source}), by which a
     * later conversation knows not to ask the same buyer again for what it was told. No model is
     * asked and nothing is charged. Failed or conflicting receipt writes are never acknowledged
     * as durable: the paid-offer correlation owner must retain uncertainty and block resale.
     * Server thread; the store answers on its own.
     *
     * @param actorId the historical Core actor whose resolved character sold the telling
     * @param characterId the exact character incarnation
     * @param buyerId the player whose actual payment completed
     * @param sale what was paid for
     * @param when the source-time boundary of the knowledge sold, fixed before approval
     * @return acknowledges only an accepted/duplicate receipt; failed or conflicting writes fail
     */
    public CompletableFuture<Void> sold(UUID actorId, UUID characterId, UUID buyerId, PaidTalk.Offer sale, Instant when) {
        Objects.requireNonNull(actorId); Objects.requireNonNull(characterId); Objects.requireNonNull(buyerId);
        Objects.requireNonNull(sale, "sale");
        Objects.requireNonNull(when, "when");
        CompletableFuture<MemoryWriteResult> write;
        try {
            write = Objects.requireNonNull(commit.remember(actorId, characterId,
                    PaidTalkReceipt.source(characterId, buyerId, sale.about(), when), sale.name(),
                    buyerId, PaidTalkReceipt.TOPIC, false, Optional.empty()), "commit");
        } catch (RuntimeException rejected) {
            write = CompletableFuture.failedFuture(rejected);
        }
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletableFuture<MemoryWriteResult> committed = write;
        committed.whenComplete((ignored, error) -> {
            try {
                log.accept("Paid talk receipt: outcome=" + (stored(committed) ? "kept" : "failed") + " character="
                        + characterId + " actor=" + actorId + " player=" + buyerId);
            } catch (RuntimeException failure) {
                // A logger that fails must not change what a character remembers.
            }
            if (stored(committed)) {
                done.complete(null);
            } else {
                done.completeExceptionally(error != null ? error
                        : new IllegalStateException("Paid talk receipt was not accepted."));
            }
        });
        return done;
    }

    private void written(DialogueTarget target, List<PublishedDialogue> batch, Held held, LanguageModelResult result,
                         Throwable failure, CompletableFuture<Void> done) {
        if (failure != null || result == null || result.status() != LanguageModelResult.Status.COMPLETED) {
            line("failed", 0, held.opinionWord(), held.nameWord(), 0, result == null || result.reason().isBlank()
                    ? "request_failed" : code(result.reason()), target);
            done.complete(null);
            return;
        }
        ConversationRecollection kept = ConversationMemoryPrompt.accepted(result.text(), batch, target.residentName(),
                held.known());
        List<ActorMemoryEntry> open = held.known().openPromises();
        boolean ofGoods = kept.settled().stream().anyMatch(closed -> closed.kept()
                && !PromiseEvidence.goodsNamed(open.get(closed.index()).summary(), itemNames).isEmpty());
        if (!ofGoods) {
            keep(target, batch, held, kept, kept.settled(), done);
            return;
        }
        // The hand-over may have come during this very talk, so the receipts are read now, not at its start.
        CompletableFuture<List<ActorMemoryEntry>> read;
        try {
            read = Objects.requireNonNull(receipts.with(target.characterId(), target.playerId()), "receipts");
        } catch (RuntimeException unavailable) {
            read = CompletableFuture.failedFuture(unavailable);
        }
        read.whenComplete((found, error) -> {
            List<ActorMemoryEntry> evidence = error != null || found == null ? List.of() : found;
            // Unbacked, a kept promise of goods is not closed at all: it stays open for a later talk.
            List<ConversationRecollection.Settled> settled = kept.settled().stream().filter(closed -> !closed.kept()
                    || PromiseEvidence.backed(open.get(closed.index()), evidence, target.playerId(), itemNames)).toList();
            keep(target, batch, held, kept, settled, done);
        });
    }

    private void keep(DialogueTarget target, List<PublishedDialogue> batch, Held held, ConversationRecollection kept,
                      List<ConversationRecollection.Settled> settled, CompletableFuture<Void> done) {
        List<ConversationMemory> memories = kept.memories().stream()
                .filter(memory -> !RecollectionChecks.claimsReceivedGoods(memory.text(), itemNames)).toList();
        List<ConversationRecollection.View> views = this.views ? kept.views() : List.of();
        boolean newOpinion = !kept.opinion().isEmpty() && !kept.opinion().equals(held.opinion())
                && !RecollectionChecks.claimsReceivedGoods(kept.opinion(), itemNames);
        boolean newName = !kept.name().isEmpty() && !kept.name().equalsIgnoreCase(held.name());
        String name = newName ? kept.name() : "";
        Optional<MemoryFold> fold = held.known().fold().filter(due -> !kept.knownOfThem().isEmpty());
        // One talk moves a regard one step at most, and a step that changes nothing is not stored.
        Optional<ConversationRecollection.Regard> regard = kept.regard().filter(ignored -> newOpinion)
                .map(wanted -> held.known().regard().orElse(ConversationRecollection.Regard.NEUTRAL).toward(wanted))
                .filter(moved -> !held.known().regard().equals(Optional.of(moved)));
        Optional<ConversationRecollection.Meeting> meeting = kept.meeting();
        if (memories.isEmpty() && !newOpinion && name.isEmpty() && views.isEmpty() && settled.isEmpty()
                && fold.isEmpty() && meeting.isEmpty()) {
            line("nothing", 0, held.opinionWord(), held.nameWord(), 0, "nothing_worth_keeping", target);
            done.complete(null);
            return;
        }
        PublishedDialogue last = batch.getLast();
        List<CompletableFuture<MemoryWriteResult>> writes = new ArrayList<>();
        List<CompletableFuture<MemoryWriteResult>> viewWrites = new ArrayList<>();
        List<CompletableFuture<MemoryWriteResult>> settledWrites = new ArrayList<>();
        List<CompletableFuture<MemoryWriteResult>> foldWrites = new ArrayList<>();
        List<CompletableFuture<MemoryWriteResult>> meetingWrites = new ArrayList<>();
        try {
            for (int index = 0; index < memories.size(); index++) {
                ConversationMemory memory = memories.get(index);
                // One stable source for each memory of this batch, so a repeated commit is a duplicate, not a second memory.
                writes.add(store(target, last, ":memory:" + index, memory.text(), memory.topic(), memory.confidential(),
                        target.playerId()));
            }
            if (newOpinion) {
                writes.add(store(target, last, ":opinion", kept.opinion(), ConversationRecollection.OPINION, false,
                        target.playerId()));
            }
            if (regard.isPresent()) {
                settledWrites.add(store(target, last, ":regard", regard.orElseThrow().word(),
                        ConversationRecollection.REGARD, false, target.playerId()));
            }
            if (!name.isEmpty()) {
                writes.add(store(target, last, ":name", name, ConversationRecollection.NAME, false, target.playerId()));
            }
            for (int index = 0; index < views.size(); index++) {
                ConversationRecollection.View view = views.get(index);
                // Kept under the name, not under a player: it is a view of whoever goes by it.
                viewWrites.add(store(target, last, ":view:" + index, view.sentence(), ConversationRecollection.REPUTE,
                        false, NameKey.id(view.of()).orElseThrow()));
            }
            if (fold.isPresent()) {
                // Time records provenance; exact selected sources travel atomically with the accepted summary.
                foldWrites.add(Objects.requireNonNull(commit.remember(target.actorId(), target.characterId(),
                        new ActorMemorySource(UUID.nameUUIDFromBytes((last.turnId() + ":fold")
                                .getBytes(StandardCharsets.UTF_8)), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,
                                fold.orElseThrow().through()), kept.knownOfThem(), target.playerId(),
                        ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE, false, Optional.of(fold.orElseThrow().coveredSources())), "commit"));
            }
            if (meeting.isPresent()) {
                // Worded by code, so that where and when are read back by code alone.
                meetingWrites.add(store(target, last, ":meeting", ai.epic.minds.memory.AppointmentAgreement.line(meeting.orElseThrow()),
                        ai.epic.minds.memory.AppointmentAgreement.TOPIC, false, target.playerId()));
            }
            for (ConversationRecollection.Settled closed : settled) {
                settledWrites.add(close(target, last, held.known().openPromises().get(closed.index()), closed.kept()));
            }
        } catch (RuntimeException rejected) {
            line("failed", 0, held.opinionWord(), held.nameWord(), 0, "write_failed", target);
            done.complete(null);
            return;
        }
        List<CompletableFuture<MemoryWriteResult>> all = new ArrayList<>(writes);
        all.addAll(viewWrites);
        all.addAll(settledWrites);
        all.addAll(foldWrites);
        all.addAll(meetingWrites);
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> {
            int stored = 0;
            int promises = 0;
            for (int index = 0; index < memories.size(); index++) {
                boolean written = stored(writes.get(index));
                stored += written ? 1 : 0;
                promises += written && ai.epic.minds.memory.ConversationMemory.PROMISE.equals(memories.get(index).topic()) ? 1 : 0;
            }
            boolean opinionStored = newOpinion && stored(writes.get(memories.size()));
            boolean nameStored = !name.isEmpty() && stored(writes.getLast());
            int viewsStored = (int) viewWrites.stream().filter(ConversationMemoryWriter::stored).count();
            boolean regardStored = regard.isPresent() && stored(settledWrites.getFirst());
            int settledStored = (int) settledWrites.stream().filter(ConversationMemoryWriter::stored).count()
                    - (regardStored ? 1 : 0);
            int folded = (int) foldWrites.stream().filter(ConversationMemoryWriter::stored).count();
            int met = (int) meetingWrites.stream().filter(ConversationMemoryWriter::stored).count();
            boolean whole = stored == memories.size() && opinionStored == newOpinion && nameStored == !name.isEmpty()
                    && viewsStored == views.size() && settledStored == settled.size()
                    && regardStored == regard.isPresent() && folded == foldWrites.size()
                    && met == meetingWrites.size();
            line(whole ? "kept" : "failed", stored, opinionStored ? "changed" : held.opinionWord(),
                    newName && nameStored ? "learned" : held.nameWord(), viewsStored, promises, settledStored, folded,
                    met, whole ? "stored" : "write_failed", target);
            done.complete(null);
        });
    }

    /**
     * What the character held of the player before the request: its view and the name it knew,
     * stripped, and the rest as the caller gave it.
     */
    private record Held(String opinion, String name, ConversationMemoryPrompt.Known known) {
        String opinionWord() {
            return opinion.isEmpty() ? "none" : "unchanged";
        }

        String nameWord() {
            return name.isEmpty() ? "none" : "kept";
        }
    }

    /**
     * @param about whom the memory is of: the player talked with, or the id of a name for a view of its bearer
     */
    private CompletableFuture<MemoryWriteResult> store(DialogueTarget target, PublishedDialogue last, String part,
                                                       String text, String topic, boolean confidential, UUID about) {
        UUID sourceId = UUID.nameUUIDFromBytes((last.turnId() + part).getBytes(StandardCharsets.UTF_8));
        return Objects.requireNonNull(commit.remember(target.actorId(), target.characterId(),
                new ActorMemorySource(sourceId, ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, last.publishedAt()),
                text, about, topic, confidential, Optional.empty()), "commit");
    }

    /**
     * Closes an open promise: its own words with how it ended, under {@link Dealings#SETTLED}, from
     * a source made of the promise's, so that a repeated close is a duplicate and closes nothing else.
     * A promise made in confidence closes in confidence, so settling it never makes it gossip.
     */
    private CompletableFuture<MemoryWriteResult> close(DialogueTarget target, PublishedDialogue last,
                                                       ActorMemoryEntry promise, boolean kept) {
        return Objects.requireNonNull(commit.remember(target.actorId(), target.characterId(),
                new ActorMemorySource(ai.epic.minds.memory.ConversationRecollection.settledPromiseSourceId(promise.source().sourceId()),
                        ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, last.publishedAt()),
                Dealings.settledLine(promise.summary(), kept), target.playerId(), ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED,
                promise.confidential(), Optional.empty()), "commit");
    }

    private static boolean stored(CompletableFuture<MemoryWriteResult> write) {
        if (write.isCompletedExceptionally()) {
            return false;
        }
        MemoryWriteResult outcome = write.getNow(null);
        return outcome == MemoryWriteResult.ACCEPTED || outcome == MemoryWriteResult.DUPLICATE;
    }

    private void line(String outcome, int count, String opinion, String name, int views, String code,
                      DialogueTarget target) {
        line(outcome, count, opinion, name, views, 0, 0, 0, 0, code, target);
    }

    private void line(String outcome, int count, String opinion, String name, int views, int promises, int settled,
                      int folded, int met, String code, DialogueTarget target) {
        try {
            log.accept("Conversation memory: outcome=" + outcome + " count=" + count + " opinion=" + opinion + " name="
                    + name + " views=" + views + " promises=" + promises + " settled=" + settled + " folded=" + folded
                    + (met > 0 ? " meeting=" + met : "") + " code=" + code
                    + " character=" + target.characterId() + " actor=" + target.actorId() + " player="
                    + target.playerId());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a character remembers.
        }
    }

    /** A provider or spend reason as one bounded lowercase word. */
    private static String code(String reason) {
        String word = reason.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        return word.length() > 48 ? word.substring(0, 48) : word;
    }
}
