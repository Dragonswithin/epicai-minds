package ai.epic.minds.runtime.village;

import ai.epic.minds.runtime.review.ConversationEntry;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.memory.ResidentExchange;
import ai.epic.minds.runtime.dialogue.Mood;
import ai.epic.minds.runtime.dialogue.PersonaTraits;
import ai.epic.minds.runtime.dialogue.ResidentExchangePrompt;
import ai.epic.minds.runtime.dialogue.ResidentRelations;
import ai.epic.minds.runtime.dialogue.ResidentSpeechPort;
import ai.epic.minds.runtime.dialogue.TurnMemories;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Encounter;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Puts words to some of the encounters between residents, and has each remember the talk.
 *
 * <p>Villagers decides when two residents stop together and holds them; this owner reads those
 * encounters through {@link ResidentEncounterPort} at each {@link #sweep} and chooses which to
 * voice. For one it voices it asks the encounter to last {@link #EXTEND_TICKS}, recalls both
 * characters' memories, the newest of each and all that each keeps of the other, has
 * {@link TurnMemories} choose for each what it may say with the other
 * as the one it is speaking with and somebody else within hearing, which a voiced talk always
 * has, so that what the other told it in confidence is not said aloud unless it cannot keep a
 * secret, and makes one model request that writes both voices
 * ({@link ResidentExchangePrompt}). A trade between the two is voiced like any other encounter,
 * under the same bounds: the port reports it once its bargain has ended, and the request is given
 * how it ended, which Villagers decided, so the words tell a bargain and decide none. What each body senses is read as the talk starts: it gives
 * each its passing {@link Mood}, and the request the hour and the weather where they stand. A
 * body that cannot be read costs the talk only that. The lines are then shown to the players
 * within hearing, one every {@link #LINE_TICKS}, over the speaker's head for
 * {@link #OVERHEAD_TICKS} where {@link ResidentSpeechPort} is offered, shortened at a word to
 * what the owner of that label shows whole. Each resident's memories of the talk and its view of
 * the other are stored as a talk with a player leaves them, with the other resident as the
 * counterpart.
 *
 * <p>Nobody asks for such a talk, so it is bounded on every side. It is off unless
 * {@code village-talk.enabled} is set. An encounter is voiced only while a player who holds the
 * permission to talk with residents is within hearing of one of the two
 * ({@link VillageAudiencePort}), so no model is asked on account of a player who may not cause
 * spend, and nobody else is shown the lines. One talk is in the making or being spoken at a time,
 * at most {@code max-per-hour} are started in any hour, and the same two residents rest
 * {@code pair-rest-minutes} between talks. A resident in a conversation with a player is
 * left to its player. The request is charged to the first resident and the server, and one that a
 * spend cap would refuse is not attempted. Each encounter is considered once.
 *
 * <p>What each takes away is stored after the final line is spoken: its memories of the talk and
 * its view of the other, with the other as the counterpart (and with it the one-word regard that
 * came with it, one step at most from where the other stood, under
 * {@link ConversationRecollection#RESIDENT_REGARD}), and, unless sharing is switched off,
 * each view it formed of somebody the other spoke of, under the topic
 * {@link ConversationRecollection#REPUTE} with {@link NameKey#id} of that name as the
 * counterpart, so that whoever goes by the name later meets it. What reaches the store has been
 * through {@link ResidentExchangePrompt#accepted(String, String, String, List, List)} with what
 * each was passing on: a resident's own telling written down again is gone, and what the other
 * let slip of a confidence is stored as a confidence whatever the reply marked.
 *
 * <p>An encounter that has ended by the time the reply arrives is dropped: nothing is shown and
 * nothing stored, though the request is paid for. One that ends while its lines are being shown
 * stops there. Recollections describe the complete generated exchange and have no attribution
 * to individual lines, so a partial exchange never changes anybody's memories or standing. A failed request, a reply
 * that is no exchange and a line that speaks as software end the talk with nothing shown.
 *
 * <p>Each encounter a permitted player could hear leaves one operator line, {@code Village talk:
 * outcome=<spoken|parted|dropped|failed|silent> code=<detail> lines=<shown> listeners=<n>
 * first=<actor uuid> second=<actor uuid>}, carrying no word that was said. {@code silent} is one
 * left without words, and its code is the bound that kept it so: {@code hourly_limit},
 * {@code resting}, {@code in_player_talk}, the spend cap's own code such as
 * {@code spend_actor_day}, {@code resident_unknown} when Villagers' resident is not the character
 * the encounter names, or {@code not_extended}. An encounter nobody could hear leaves no line.
 * A talk whose first line was shown leaves a second line once the store has answered,
 * {@code Village talk memory: outcome=<kept|nothing|failed> count=<stored> views=<n> code=<stored|
 * nothing_worth_keeping|write_failed> first=<actor uuid> second=<actor uuid>}: how many memories
 * and changed views the two together had stored, how many of what was handed to the store were
 * views of somebody the other spoke of (a tale crossing the village; none with sharing switched
 * off), {@code nothing} when neither took anything away, and {@code failed} when any of it could
 * not be stored.
 *
 * <p>Every method is called on the server thread; recall and provider results arrive on other
 * threads and return through the supplied dispatcher before anything is read or shown. State is
 * guarded by this object's monitor. The memory line alone is written from whichever thread the
 * store answers on, and reads no state. Closing stops new talks and abandons the one in progress;
 * it closes neither the mind service nor Villagers.
 */
public final class VillageTalk implements AutoCloseable {
    /** Server ticks between {@link #sweep} calls. */
    public static final int SWEEP_PERIOD_TICKS = 20;
    /** Ticks a voiced encounter is asked to last: time for the model and for six lines to be read. */
    static final int EXTEND_TICKS = 400;
    /** Ticks between two shown lines. */
    static final int LINE_TICKS = 40;
    /** Ticks a line stays over its speaker's head: until the other has answered. */
    static final int OVERHEAD_TICKS = 70;
    /** Encounters remembered as already considered. */
    static final int MAX_CONSIDERED = 256;
    private static final long HOUR_MILLIS = 3_600_000L;

    private final Supplier<Optional<ResidentEncounterPort>> encounters;
    private final Supplier<Optional<ResidentSpeechPort>> speech;
    private final VillageAudiencePort audience;
    private final Function<UUID, Optional<VillagerMindContext>> residentOf;
    private final Function<UUID, Optional<PersonaSheet>> sheetOf;
    private final Function<VillagerMindContext, Optional<JsonObject>> musicOf;
    private final Predicate<UUID> inPlayerTalk;
    private final Mind mind;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final Clock clock;
    private final VillageTalkSettings settings;
    private final boolean gossip;
    private final Consumer<String> log;
    private final Set<UUID> considered = new LinkedHashSet<>();
    private final ArrayDeque<Long> started = new ArrayDeque<>();
    private final Map<String, Long> restsUntil = new HashMap<>();
    private final Map<UUID, VoicedEncounter> voiced = new HashMap<>();
    private Consumer<ConversationEntry> transcript = ignored -> { };

    public synchronized void recordConversations(Consumer<ConversationEntry> sink) {
        transcript = Objects.requireNonNull(sink);
    }

    private Talk talk;
    private boolean closed;

    /** The mind-service operations a village talk needs, under the names {@code DetachedMind} gives them. */
    public interface Mind {
        /**
         * A character's newest memories and what it keeps of the ones in {@code with}, read without a
         * conversation binding.
         */
        CompletableFuture<List<ActorMemoryEntry>> recallCharacter(UUID characterId, int limit, Set<UUID> with);

        /** The spend cap that would refuse a request for this actor now, if any. */
        Optional<String> spendRefusal(UUID actorId);

        /** What this actor's body senses now, as a dialogue turn is given it; empty when it cannot be read. */
        Optional<JsonObject> observedNow(UUID actorId);

        /** Submits a request outside any conversation, charged to its actor and the server. */
        CompletableFuture<LanguageModelResult> generateDetached(LanguageModelRequest request);

        /** Stores one memory of a talk for a character, with whoever it was with. */
        CompletableFuture<MemoryWriteResult> rememberConversation(UUID actorId, UUID characterId,
                                                                  ActorMemorySource source, String summary,
                                                                  UUID counterpart, String topic, boolean confidential, java.util.Optional<java.util.Set<UUID>> foldedSources);
    }

    /**
     * @param encounters resolves the encounter port at each sweep; empty while Villagers offers none
     * @param speech resolves the overhead-speech port at each line; empty where lines show in chat alone
     * @param audience who may hear a resident, and the way to show them a line
     * @param residentOf a resident's current identity by Core actor, read on the server thread
     * @param sheetOf a character's written sheet when it is on hand; none is asked for here
     * @param inPlayerTalk whether an actor is in a player's conversation
     * @param gossip false when the operator has switched sharing off, so nobody passes anything on
     * @param log receives the operator lines; called on the server thread and, for the memory
     *     line, on the thread the store answers on
     */
    public VillageTalk(Supplier<Optional<ResidentEncounterPort>> encounters,
                       Supplier<Optional<ResidentSpeechPort>> speech, VillageAudiencePort audience,
                       Function<UUID, Optional<VillagerMindContext>> residentOf,
                       Function<UUID, Optional<PersonaSheet>> sheetOf,
                       Function<VillagerMindContext, Optional<JsonObject>> musicOf, Predicate<UUID> inPlayerTalk, Mind mind,
                       Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, Clock clock,
                       VillageTalkSettings settings, boolean gossip, Consumer<String> log) {
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.speech = Objects.requireNonNull(speech, "speech");
        this.audience = Objects.requireNonNull(audience, "audience");
        this.residentOf = Objects.requireNonNull(residentOf, "residentOf");
        this.sheetOf = Objects.requireNonNull(sheetOf, "sheetOf");
        this.musicOf = Objects.requireNonNull(musicOf, "musicOf");
        this.inPlayerTalk = Objects.requireNonNull(inPlayerTalk, "inPlayerTalk");
        this.mind = Objects.requireNonNull(mind, "mind");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.gossip = gossip;
        this.log = Objects.requireNonNull(log, "log");
    }

    /**
     * Shows the next line of the talk in progress and, when none is, considers the encounters
     * there are. Server thread only; does nothing off it, when switched off or after close.
     */
    public synchronized void sweep() {
        if (closed || !settings.enabled() || !serverThread.getAsBoolean()) {
            return;
        }
        Optional<ResidentEncounterPort> port;
        List<Encounter> current;
        try {
            port = Objects.requireNonNull(encounters.get(), "encounters");
            current = port.isEmpty() ? List.of() : List.copyOf(port.orElseThrow().current());
        } catch (RuntimeException | LinkageError unavailable) {
            return; // Villagers is reloading or gone: the next sweep asks again.
        }
        voiced.keySet().removeIf(id -> current.stream().noneMatch(encounter -> encounter.id().equals(id)));
        if (talk != null) {
            speak(current);
        } else if (port.isPresent()) {
            for (Encounter encounter : current) {
                if (consider(port.orElseThrow(), encounter)) {
                    break;
                }
            }
        }
    }

    /** The active non-trade conversation a player could actually join. No read starts or extends a meeting. */
    public synchronized Optional<VoicedEncounter> joinable(UUID actor, UUID character) {
        return voiced.values().stream().filter(original -> original.companion(actor, character).isPresent()).findFirst();
    }

    /** Stops only this original ambient script once Villagers accepted an actual player into the pair. */
    public synchronized void joined(UUID encounter) {
        voiced.remove(encounter);
        if (talk != null && talk.encounter.id().equals(encounter)) {
            finish(talk, "joined", "player_joined");
        }
    }

    /** Decides once whether to voice this encounter; true when a talk was started. */
    private boolean consider(ResidentEncounterPort port, Encounter encounter) {
        if (!considered.add(encounter.id())) {
            return false;
        }
        if (considered.size() > MAX_CONSIDERED) {
            considered.remove(considered.iterator().next());
        }
        long now = clock.millis();
        while (!started.isEmpty() && now - started.peekFirst() >= HOUR_MILLIS) {
            started.removeFirst();
        }
        String pair = pair(encounter);
        try {
            if (listeners(encounter).isEmpty()) {
                return false; // Nobody to hear it: the commonest case by far, and not worth a line.
            }
            if (started.size() >= settings.maxPerHour()) {
                return silent(encounter, "hourly_limit");
            }
            if (restsUntil.getOrDefault(pair, Long.MIN_VALUE) > now) {
                return silent(encounter, "resting");
            }
            if (inPlayerTalk.test(encounter.firstActor()) || inPlayerTalk.test(encounter.secondActor())) {
                return silent(encounter, "in_player_talk");
            }
            Optional<String> capped = mind.spendRefusal(encounter.firstActor());
            if (capped.isPresent()) {
                return silent(encounter, code(capped.orElseThrow()));
            }
            Optional<VillagerMindContext> first = residentOf.apply(encounter.firstActor());
            Optional<VillagerMindContext> second = residentOf.apply(encounter.secondActor());
            if (first.isEmpty() || second.isEmpty() || encounter.firstCharacter().equals(encounter.secondCharacter())
                    || !first.orElseThrow().characterId().equals(encounter.firstCharacter())
                    || !second.orElseThrow().characterId().equals(encounter.secondCharacter())) {
                return silent(encounter, "resident_unknown");
            }
            if (port.extend(encounter.id(), EXTEND_TICKS).isEmpty()) {
                return silent(encounter, "not_extended");
            }
            Talk begun = new Talk(encounter, first.orElseThrow(), second.orElseThrow());
            begun.firstMusic = musicOf.apply(begun.first).map(JsonObject::deepCopy);
            begun.secondMusic = musicOf.apply(begun.second).map(JsonObject::deepCopy);
            begun.firstSenses = senses(encounter.firstActor());
            begun.secondSenses = senses(encounter.secondActor());
            talk = begun;
            started.addLast(now);
            if (restsUntil.size() >= MAX_CONSIDERED) {
                restsUntil.values().removeIf(until -> until <= now);
            }
            restsUntil.put(pair, now + settings.pairRestMinutes() * 60_000L);
            // Each is read what it keeps of the other, and what it has been told of whoever goes by the other's name.
            Objects.requireNonNull(mind.recallCharacter(encounter.firstCharacter(), TurnMemories.CANDIDATES,
                            knownAs(encounter.secondCharacter(), begun.second)), "recall")
                    .thenCombine(Objects.requireNonNull(mind.recallCharacter(encounter.secondCharacter(),
                            TurnMemories.CANDIDATES, knownAs(encounter.firstCharacter(), begun.first)), "recall"),
                            (hers, his) -> List.of(hers, his))
                    .whenComplete((recalled, failure) -> post(begun, () -> recalled(begun, recalled, failure)));
            return true;
        } catch (RuntimeException | LinkageError failure) {
            if (talk != null && talk.encounter.id().equals(encounter.id())) {
                finish(talk, "failed", "start_failed");
            }
            return false;
        }
    }

    private synchronized void recalled(Talk begun, List<List<ActorMemoryEntry>> recalled, Throwable failure) {
        if (talk != begun || closed) {
            return;
        }
        if (failure != null || recalled == null) {
            finish(begun, "failed", "recall_failed");
            return;
        }
        try {
            // Each knows the other by name, so what it has heard said of that name is of the one before it.
            // A talk is voiced only where a player can hear it, so what the other told it in confidence is
            // not for this talk, unless it cannot hold its tongue.
            begun.firstKnows = TurnMemories.select(recalled.get(0), begun.encounter.secondCharacter(),
                    PersonaTraits.of(begun.encounter.firstCharacter()), gossip, "", true,
                    Optional.of(begun.second.displayName()));
            begun.secondKnows = TurnMemories.select(recalled.get(1), begun.encounter.firstCharacter(),
                    PersonaTraits.of(begun.encounter.secondCharacter()), gossip, "", true,
                    Optional.of(begun.first.displayName()));
            begun.firstRegard = ResidentRelations.standing(recalled.get(0), begun.encounter.secondCharacter(), true);
            begun.secondRegard = ResidentRelations.standing(recalled.get(1), begun.encounter.firstCharacter(), true);
            begun.capturedListeners = Set.copyOf(listeners(begun.encounter));
            if (begun.capturedListeners.isEmpty()) {
                finish(begun, "silent", "nobody_in_hearing");
                return;
            }
            LanguageModelRequest request = ResidentExchangePrompt.request(
                    new ResidentExchangePrompt.Speaker(begun.first, sheetOf.apply(begun.encounter.firstCharacter()),
                            begun.firstKnows, begun.firstSenses.flatMap(Mood::of), begun.firstMusic),
                    new ResidentExchangePrompt.Speaker(begun.second, sheetOf.apply(begun.encounter.secondCharacter()),
                            begun.secondKnows, begun.secondSenses.flatMap(Mood::of), begun.secondMusic),
                    occasion(begun.encounter.cause()),
                    begun.firstSenses.flatMap(ResidentExchangePrompt.Scene::of)
                            .or(() -> begun.secondSenses.flatMap(ResidentExchangePrompt.Scene::of)),
                    begun.encounter.deal().map(deal -> bargain(deal, begun.encounter)));
            begun.requestId = request.requestId();
            Objects.requireNonNull(mind.generateDetached(request), "generate")
                    .whenComplete((result, error) -> post(begun, () -> generated(begun, result, error)));
        } catch (RuntimeException | LinkageError error) {
            finish(begun, "failed", "request_failed");
        }
    }

    private synchronized void generated(Talk begun, LanguageModelResult result, Throwable failure) {
        if (talk != begun || closed) {
            return;
        }
        if (failure != null || result == null || result.status() != LanguageModelResult.Status.COMPLETED) {
            finish(begun, "failed", result == null || result.reason().isBlank() ? "request_failed" : code(result.reason()));
            return;
        }
        Optional<ResidentExchange> exchange = ResidentExchangePrompt.accepted(result.text(),
                begun.first.displayName(), begun.second.displayName(), begun.firstKnows.hearsay(),
                begun.secondKnows.hearsay());
        if (begun.encounter.deal().isPresent()) {
            exchange = exchange.filter(ai.epic.minds.runtime.dialogue.ResidentTradeSpeech::speaksOfTrade);
        }
        if (exchange.isEmpty()) {
            finish(begun, "failed", "exchange_refused");
            return;
        }
        boolean stillTogether;
        try {
            stillTogether = encounters.get().map(port -> port.current().stream()
                    .anyMatch(current -> current.id().equals(begun.encounter.id()))).orElse(false);
        } catch (RuntimeException | LinkageError unavailable) {
            stillTogether = false;
        }
        if (!stillTogether) {
            finish(begun, "dropped", "encounter_ended"); // They parted before a word was ready: nothing was said.
            return;
        }
        begun.exchange = exchange.orElseThrow();
        say(begun);
    }

    /** Shows the next line of the talk in progress when it is due, or ends it when the two have parted. */
    private void speak(List<Encounter> current) {
        Talk speaking = talk;
        if (speaking.exchange == null) {
            return; // Still being written.
        }
        if (current.stream().noneMatch(encounter -> encounter.id().equals(speaking.encounter.id()))) {
            finish(speaking, "parted", "encounter_ended");
            return;
        }
        speaking.ticksToNextLine -= SWEEP_PERIOD_TICKS;
        if (speaking.ticksToNextLine <= 0) {
            say(speaking);
        }
    }

    private void say(Talk speaking) {
        ResidentExchange.Line line = speaking.exchange.lines().get(speaking.shown);
        String speaker = (line.firstSpeaks() ? speaking.first : speaking.second).displayName();
        String listener = (line.firstSpeaks() ? speaking.second : speaking.first).displayName();
        List<UUID> hearing = listeners(speaking.encounter).stream().filter(speaking.capturedListeners::contains).toList();
        speaking.heardBy = Math.max(speaking.heardBy, hearing.size());
        for (UUID player : hearing) {
            try {
                var source = line.firstSpeaks() ? speaking.first : speaking.second;
                audience.tell(player, source.actorId(), source.characterId(), speaker + " to " + listener + ": " + line.text());
            } catch (RuntimeException | LinkageError failure) {
                // One listener who could not be told does not silence the talk for the others.
            }
        }
        if (!hearing.isEmpty()) {
            try {
                UUID speakingActor = line.firstSpeaks() ? speaking.encounter.firstActor() : speaking.encounter.secondActor();
                speech.get().ifPresent(overhead -> {
                    String displayed = ResidentSpeechPort.shortened(line.text(), overhead.maxCharacters());
                    if (overhead.say(speakingActor, displayed, OVERHEAD_TICKS, hearing)) {
                        var from = line.firstSpeaks() ? speaking.first : speaking.second;
                        var to = line.firstSpeaks() ? speaking.second : speaking.first;
                        transcript.accept(new ConversationEntry(speaking.encounter.id(),
                                speaking.requestId, "encounter", "village", "overhead", from.characterId(), speaker, null,
                                to.characterId(), listener, displayed));
                        if (speaking.encounter.cause() != ResidentEncounterPort.Cause.TRADE) {
                            for (UUID player : hearing) {
                                speaking.heardLines.put(player, speaker + ": " + displayed);
                            }
                            voiced.put(speaking.encounter.id(), new VoicedEncounter(speaking.encounter,
                                    speaking.first.displayName(), speaking.second.displayName(), speaking.heardLines));
                        }
                    }
                });
            } catch (RuntimeException | LinkageError failure) {
                // The chat line was shown; a label that could not be set changes nothing else.
            }
        }
        speaking.shown++;
        speaking.ticksToNextLine = LINE_TICKS;
        if (speaking.shown == speaking.exchange.lines().size()) {
            // Each summary, opinion and third-party view describes the whole exchange.
            remember(speaking);
            finish(speaking, "spoken", "said");
        }
    }

    /** Stores what each of the two takes away, and reports how much of it the store kept once it has answered. */
    private void remember(Talk spoken) {
        List<CompletableFuture<MemoryWriteResult>> writes = new ArrayList<>();
        // Views of people the other spoke of, handed to the store: how many tales crossed in this talk.
        List<CompletableFuture<MemoryWriteResult>> views = new ArrayList<>();
        boolean handed = store(spoken, true, writes, views) & store(spoken, false, writes, views);
        Encounter encounter = spoken.encounter;
        if (writes.isEmpty()) {
            remembered(encounter, handed ? "nothing" : "failed", 0, 0, handed ? "nothing_worth_keeping" : "write_failed");
            return;
        }
        CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).whenComplete((ignored, error) -> {
            int stored = 0;
            for (CompletableFuture<MemoryWriteResult> write : writes) {
                MemoryWriteResult result = write.isCompletedExceptionally() ? null : write.getNow(null);
                stored += result == MemoryWriteResult.ACCEPTED || result == MemoryWriteResult.DUPLICATE ? 1 : 0;
            }
            boolean all = handed && stored == writes.size();
            remembered(encounter, all ? "kept" : "failed", stored, views.size(), all ? "stored" : "write_failed");
        });
    }

    /**
     * Hands the store what one of the two takes away, with the other as the one it was talking
     * with, each view of somebody the other spoke of also into {@code views}; false when the store
     * would not take it. What was said stands either way: a resident
     * that could not store it has simply forgotten it.
     */
    private boolean store(Talk spoken, boolean firstSide, List<CompletableFuture<MemoryWriteResult>> writes,
                          List<CompletableFuture<MemoryWriteResult>> views) {
        ConversationRecollection taken = firstSide ? spoken.exchange.first() : spoken.exchange.second();
        VillagerMindContext owner = firstSide ? spoken.first : spoken.second;
        UUID other = firstSide ? spoken.encounter.secondCharacter() : spoken.encounter.firstCharacter();
        String held = (firstSide ? spoken.firstKnows : spoken.secondKnows).opinion().map(String::strip).orElse("");
        String side = spoken.encounter.id() + (firstSide ? ":first" : ":second");
        try {
            for (int index = 0; index < taken.memories().size(); index++) {
                ConversationMemory memory = taken.memories().get(index);
                writes.add(Objects.requireNonNull(mind.rememberConversation(owner.actorId(), owner.characterId(),
                        source(side + ":memory:" + index), memory.text(), other, memory.topic(), memory.confidential(), java.util.Optional.empty()),
                        "write"));
            }
            if (!taken.opinion().isEmpty() && !taken.opinion().equals(held)) {
                writes.add(Objects.requireNonNull(mind.rememberConversation(owner.actorId(), owner.characterId(),
                        source(side + ":opinion"), taken.opinion(), other, ConversationRecollection.OPINION, false, java.util.Optional.empty()), "write"));
                // Where the other now stands with it, in one word, one step at most from where it stood.
                Optional<ConversationRecollection.Regard> before = firstSide ? spoken.firstRegard : spoken.secondRegard;
                Optional<ConversationRecollection.Regard> moved = taken.regard().map(wanted ->
                        before.orElse(ConversationRecollection.Regard.NEUTRAL).toward(wanted))
                        .filter(regard -> !before.equals(Optional.of(regard)));
                if (moved.isPresent()) {
                    writes.add(Objects.requireNonNull(mind.rememberConversation(owner.actorId(), owner.characterId(),
                            source(side + ":regard"), moved.orElseThrow().word(), other,
                            ConversationRecollection.RESIDENT_REGARD, false, java.util.Optional.empty()), "write"));
                }
            }
            for (int index = 0; gossip && index < taken.views().size(); index++) {
                // What it now thinks of somebody the other spoke of, kept under that name: how a tale crosses a village.
                ConversationRecollection.View view = taken.views().get(index);
                CompletableFuture<MemoryWriteResult> write = Objects.requireNonNull(mind.rememberConversation(
                        owner.actorId(), owner.characterId(), source(side + ":view:" + index), view.sentence(),
                        NameKey.id(view.of()).orElseThrow(), ConversationRecollection.REPUTE, false, java.util.Optional.empty()), "write");
                writes.add(write);
                views.add(write);
            }
            return true;
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    private void remembered(Encounter encounter, String outcome, int count, int views, String code) {
        try {
            log.accept("Village talk memory: outcome=" + outcome + " count=" + count + " views=" + views + " code=" + code
                    + " first=" + encounter.firstActor() + " second=" + encounter.secondActor());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what residents say or remember.
        }
    }

    private ActorMemorySource source(String part) {
        return new ActorMemorySource(UUID.nameUUIDFromBytes(("epicai-minds/village-talk/" + part)
                .getBytes(StandardCharsets.UTF_8)), ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, clock.instant());
    }

    /** What a resident's body senses now, or nothing when it cannot be read: the talk goes on without it. */
    private Optional<JsonObject> senses(UUID actorId) {
        try {
            return Objects.requireNonNull(mind.observedNow(actorId), "observed");
        } catch (RuntimeException | LinkageError unread) {
            return Optional.empty();
        }
    }

    private List<UUID> listeners(Encounter encounter) {
        Set<UUID> hearing = new LinkedHashSet<>(audience.listeners(encounter.firstActor()));
        hearing.addAll(audience.listeners(encounter.secondActor()));
        return List.copyOf(hearing);
    }

    private void finish(Talk ended, String outcome, String code) {
        if (talk == ended) {
            talk = null;
        }
        try {
            audience.ended(ended.encounter.firstActor(), ended.encounter.firstCharacter(), outcome.equals("spoken"));
            audience.ended(ended.encounter.secondActor(), ended.encounter.secondCharacter(), outcome.equals("spoken"));
        } catch (RuntimeException | LinkageError unavailable) { /* Display cleanup never changes spoken facts. */ }
        report(ended.encounter, outcome, code, ended.shown, ended.heardBy);
    }

    /** Reports the bound that left an audible encounter without words; false, for the caller to return. */
    private boolean silent(Encounter encounter, String code) {
        report(encounter, "silent", code, 0, 0);
        return false;
    }

    private void report(Encounter encounter, String outcome, String code, int shown, int heardBy) {
        try {
            log.accept("Village talk: outcome=" + outcome + " code=" + code + " lines=" + shown + " listeners="
                    + heardBy + " first=" + encounter.firstActor() + " second=" + encounter.secondActor());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what residents say or remember.
        }
    }

    /** Runs a continuation on the server thread; a refused post abandons the talk it belongs to. */
    private void post(Talk begun, Runnable continuation) {
        try {
            dispatchMain.accept(continuation);
        } catch (RuntimeException refused) {
            synchronized (this) {
                if (talk == begun) {
                    talk = null;
                }
            }
        }
    }

    /** Stops new talks and abandons the one in progress; a request already sent runs out and is paid for. */
    @Override
    public synchronized void close() {
        voiced.clear();
        closed = true;
        if (talk != null) { finish(talk, "closed", "closed"); }
    }

    private static ResidentExchangePrompt.Occasion occasion(ResidentEncounterPort.Cause cause) {
        return switch (cause) {
            case PASSING -> ResidentExchangePrompt.Occasion.PASSING;
            case AT_FEATURE -> ResidentExchangePrompt.Occasion.AT_A_GATHERING_PLACE;
            case HAND_OVER -> ResidentExchangePrompt.Occasion.HAND_OVER;
            case TRADE -> ResidentExchangePrompt.Occasion.TRADE;
        };
    }

    /** A trade's bargain as the request is given it: the same facts, with the buyer as first or second. */
    private static ResidentExchangePrompt.Bargain bargain(ResidentEncounterPort.Deal deal, Encounter encounter) {
        return new ResidentExchangePrompt.Bargain(deal.buyer().equals(encounter.firstCharacter()),
                goods(deal.wanted()), deal.payment().map(VillageTalk::goods), deal.struck(), deal.couldNotSpare(),
                deal.sellerFloor(), deal.buyerCeiling(), deal.rounds());
    }

    private static ResidentExchangePrompt.Goods goods(ResidentEncounterPort.Goods goods) {
        return new ResidentExchangePrompt.Goods(goods.thing(), goods.count());
    }

    /** The two characters in a fixed order, so a pair rests whichever of them an encounter names first. */
    private static String pair(Encounter encounter) {
        String one = encounter.firstCharacter().toString();
        String two = encounter.secondCharacter().toString();
        return one.compareTo(two) <= 0 ? one + "/" + two : two + "/" + one;
    }

    /** A provider or spend reason as one bounded lowercase word. */
    private static String code(String reason) {
        String word = reason.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        return word.length() > 48 ? word.substring(0, 48) : word;
    }

    /** Whom a resident's memories of another are kept under: that one's character, and the key of its name. */
    private static Set<UUID> knownAs(UUID character, VillagerMindContext resident) {
        Set<UUID> ids = new LinkedHashSet<>();
        ids.add(character);
        NameKey.id(resident.displayName()).ifPresent(ids::add);
        return ids;
    }

    /** One voiced encounter from its start to its last line. */
    private static final class Talk {
        private final Encounter encounter;
        private final VillagerMindContext first;
        private final VillagerMindContext second;
        private TurnMemories firstKnows = TurnMemories.NONE;
        private TurnMemories secondKnows = TurnMemories.NONE;
        /** Where each stood with the other before the talk, from which it moves one step at most. */
        private Optional<ConversationRecollection.Regard> firstRegard = Optional.empty();
        private Optional<ConversationRecollection.Regard> secondRegard = Optional.empty();
        private Optional<JsonObject> firstMusic = Optional.empty();
        private Optional<JsonObject> secondMusic = Optional.empty();
        private Optional<JsonObject> firstSenses = Optional.empty();
        private Optional<JsonObject> secondSenses = Optional.empty();
        private UUID requestId;
        private ResidentExchange exchange;
        private Set<UUID> capturedListeners = Set.of();
        private final Map<UUID, String> heardLines = new HashMap<>();
        private int shown;
        private int ticksToNextLine;
        private int heardBy;

        private Talk(Encounter encounter, VillagerMindContext first, VillagerMindContext second) {
            this.encounter = encounter;
            this.first = first;
            this.second = second;
        }
    }
}
