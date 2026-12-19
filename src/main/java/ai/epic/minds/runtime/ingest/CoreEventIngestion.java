package ai.epic.minds.runtime.ingest;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.EventCursor;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.core.api.trade.TradeService;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PlayerDealRecord;
import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.MemoryWriteResult;
import ai.epic.minds.runtime.villagers.AttributedResident;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

/**
 * Turns Core's durable event journal into character memories, at most once per remembered source.
 *
 * <p>{@link #start} loads the saved {@link IngestionCursor} for consumer {@value #CONSUMER_ID}
 * through the {@link ObservedMemoryPort}. Each {@link #poll} on the Paper server thread then
 * reads up to {@code maxEventsPerPoll} events after that cursor with {@link EventService#replay}.
 * {@link CoreEventMemoryPolicy} picks the remembered ones, and each {@code exchange_completed}
 * event is read back from Core's {@link TradeService} ledger for {@link ExchangeMemoryPolicy}, one
 * line for each actor party, and each completed world action from its receipt in Core's
 * {@link WorldActionService} for {@link CatchMemoryPolicy}, a fisher's line for what it caught (a
 * receipt Core no longer retains drops that action). The supplied {@code residentAt} names the character each event belongs
 * to, refusing a character newer than the event. Each observation becomes one write with a
 * deterministic source id. Each poll reuses its own scratch list for one event at a time and sends
 * only admitted writes and the final cursor to storage. One batch is in flight at a time.
 * The cursor is saved only after every write in the batch completed, and is used in memory only
 * after that save succeeded. A failure therefore replays the same events next poll, and the
 * existing receipts make them duplicates.
 *
 * <p>A batch stops before the event that would exceed {@code maxMemoriesPerPoll}, except that the
 * first event of a batch always fits, so an exchange's two lines stay together even at a limit of
 * one. It also stops before an event whose character or ledger read is {@code UNAVAILABLE}
 * (Villagers disabled or reloading), so those events wait rather than being lost. Other attribution
 * failures drop that party, and a settlement that left Core's bounded ledger drops the event; a
 * resident counterpart who cannot be named is remembered as "Someone". A line that is about a
 * player, the one who attacked, was seen building or was traded with, is stored with that player
 * and a topic, so the resident's own rule for what it tells one player of another applies to it.
 * A line that says where a thing was (witnessed building) asks the supplied {@link WitnessedPlace}
 * for the witness's own word for the spot and says "near me" when there is none. Such a line
 * never holds a name: a resident knows a player only by the name that player gave it (the maintainer,
 * 2026-11-10), which may come after the event or change, so the line calls the player
 * {@link ai.epic.minds.memory.ActorMemoryEntry#UNNAMED_PLAYER} and whoever reads the memory for
 * somebody says who it was. A cursor the
 * journal no longer holds ({@code cursor_not_retained}) logs one gap warning and resumes from the
 * oldest retained event: the missed events are not recoverable. A batch that stored or refused a
 * memory logs one line, {@code Event memories: stored=<n> about_players=<n> known=<n> refused=<n>
 * cursor=<boot>:<sequence>}, where {@code known} counts repeats storage already held for their
 * window, an exchange of other amounts with the same neighbour among them; a batch of repeats
 * alone is silent. Logs name only outcome codes, cursors and counts, never memory text. Each
 * newly stored memory about a player is also told, by actor, player and topic, to the
 * {@link DeedListener} (a resident's first word, {@code FirstWords}), on the storage worker.
 *
 * <p>The caller schedules {@link #poll} and cancels that schedule on disable. {@link #close}
 * stops new polls; a batch already handed to storage finishes or fails there. No Core actor is
 * controlled and no model is called.
 */
public final class CoreEventIngestion implements AutoCloseable {
    /** The cursor row this consumer owns in {@code epicai_minds_ingestion_cursors}. */
    public static final String CONSUMER_ID = "core-events";

    private enum State { NEW, LOADING, READY, FAILED, CLOSED }

    private final EventService events;
    private final ObservedMemoryPort memory;
    private final TradeService trades;
    private final WorldActionService worldActions;
    private final BiFunction<UUID, Instant, ApiResult<AttributedResident>> residentAt;
    private final WitnessedPlace places;
    private final DeedListener deeds;
    private final BooleanSupplier serverThread;
    private final EventIngestionSettings settings;
    private final Logger logger;
    private State state = State.NEW;
    private Optional<EventCursor> cursor = Optional.empty();
    private boolean inFlight;
    private String lastProblem;

    /**
     * Says where a thing a resident witnessed was, in words that resident would use for the place,
     * such as {@code by the village bell}; empty when it has no better word than "near me". Asked
     * on the server thread; an implementer that cannot answer returns empty rather than throwing.
     */
    @FunctionalInterface
    public interface WitnessedPlace {
        /**
         * @param actorId the witness's Core actor
         * @param characterId the witness's character, whose own home is "my home"
         */
        Optional<String> where(UUID actorId, UUID characterId, double x, double y, double z);
    }

    /** Ingestion that says of every witnessed thing only that it was near the witness. */
    public CoreEventIngestion(EventService events, TradeService trades, WorldActionService worldActions,
                              ObservedMemoryPort memory,
                              BiFunction<UUID, Instant, ApiResult<AttributedResident>> residentAt,
                              BooleanSupplier serverThread, EventIngestionSettings settings, Logger logger) {
        this(events, trades, worldActions, memory, residentAt, (actor, character, x, y, z) -> Optional.empty(),
                serverThread, settings, logger);
    }

    /**
     * Told of each memory about a player that a batch newly stored, so that the resident may speak
     * of it ({@code FirstWords}); called on the storage worker, and a failure of it changes nothing.
     */
    public interface DeedListener {
        /**
         * @param topic the memory's topic, {@link CoreEventMemoryPolicy#ATTACK_TOPIC} for a blow and
         *     {@link CoreEventMemoryPolicy#BUILDING_TOPIC} for building, among others
         */
        void stored(UUID actorId, UUID playerId, String topic);
    }

    /** Ingestion whose stored deeds nobody is told of. */
    public CoreEventIngestion(EventService events, TradeService trades, WorldActionService worldActions,
                              ObservedMemoryPort memory,
                              BiFunction<UUID, Instant, ApiResult<AttributedResident>> residentAt, WitnessedPlace places,
                              BooleanSupplier serverThread, EventIngestionSettings settings, Logger logger) {
        this(events, trades, worldActions, memory, residentAt, places, serverThread, settings, logger,
                (actor, player, topic) -> { });
    }

    /** Retains collaborators only; construction reads no journal and touches no storage. */
    public CoreEventIngestion(EventService events, TradeService trades, WorldActionService worldActions,
                              ObservedMemoryPort memory,
                              BiFunction<UUID, Instant, ApiResult<AttributedResident>> residentAt, WitnessedPlace places,
                              BooleanSupplier serverThread, EventIngestionSettings settings, Logger logger,
                              DeedListener deeds) {
        this.deeds = Objects.requireNonNull(deeds, "deeds");
        this.events = Objects.requireNonNull(events, "events");
        this.trades = Objects.requireNonNull(trades, "trades");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.residentAt = Objects.requireNonNull(residentAt, "residentAt");
        this.places = Objects.requireNonNull(places, "places");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Loads the saved cursor once; polls before it loads do nothing. */
    public synchronized void start() {
        if (state != State.NEW) {
            throw new IllegalStateException("Core event ingestion can only start once.");
        }
        state = State.LOADING;
        CompletableFuture<Optional<IngestionCursor>> loaded;
        try {
            loaded = memory.loadCursor(CONSUMER_ID);
        } catch (RuntimeException failure) {
            loaded = CompletableFuture.failedFuture(failure);
        }
        loaded.whenComplete(this::loaded);
    }

    private synchronized void loaded(Optional<IngestionCursor> saved, Throwable failure) {
        if (state != State.LOADING) {
            return;
        }
        if (failure != null || saved == null) {
            state = State.FAILED;
            logger.warning("Core event ingestion is off: its saved cursor could not be read ("
                    + (failure == null ? "no result" : failure.getClass().getSimpleName()) + ").");
            return;
        }
        cursor = saved.map(position -> new EventCursor(position.runId(), position.sequence()));
        state = State.READY;
    }

    /** Reads one bounded journal page and admits its memories; server thread only. */
    public synchronized void poll() {
        if (state != State.READY || inFlight || !serverThread.getAsBoolean()) {
            return;
        }
        ApiResult<List<CoreEvent>> page;
        try {
            page = events.replay(cursor, settings.maxEventsPerPoll());
        } catch (RuntimeException failure) {
            problem("replay_failed_" + failure.getClass().getSimpleName());
            return;
        }
        if (!page.succeeded()) {
            if (page.outcome() == ApiOutcome.NOT_FOUND && page.code().equals("cursor_not_retained")) {
                logger.warning("Core's event journal no longer holds ingestion cursor "
                        + cursor.map(CoreEventIngestion::describe).orElse("(oldest)")
                        + "; events after it were missed. Resuming from the oldest retained event.");
                cursor = Optional.empty();
            } else {
                problem("replay_" + page.code());
            }
            return;
        }
        List<CoreEvent> eventsToRead = page.value().orElseThrow();
        if (eventsToRead.isEmpty()) {
            return;
        }
        List<Write> writes = new ArrayList<>();
        Set<UUID> sources = new HashSet<>();
        List<Write> eventWrites = new ArrayList<>(2);
        CoreEvent last = null;
        for (CoreEvent event : eventsToRead) {
            if (!collect(event, eventWrites)) {
                break;
            }
            if (!eventWrites.isEmpty()) {
                eventWrites.removeIf(write -> sources.contains(write.source.sourceId()));
            }
            if (!writes.isEmpty() && writes.size() + eventWrites.size() > settings.maxMemoriesPerPoll()) {
                break;
            }
            last = event;
            if (eventWrites.isEmpty()) {
                continue;
            }
            for (int index = 0; index < eventWrites.size(); index++) {
                Write write = eventWrites.get(index);
                sources.add(write.source.sourceId());
                writes.add(write);
            }
            eventWrites.clear();
        }
        if (last != null) {
            commit(writes, EventCursor.of(last));
        }
    }

    /** Adds what this event's actors remember; false means it must wait and the batch stops here. */
    private boolean collect(CoreEvent event, List<Write> into) {
        Optional<ExchangeRequestId> exchange = ExchangeMemoryPolicy.completedExchange(event);
        if (exchange.isPresent()) {
            return collectExchange(exchange.orElseThrow(), into);
        }
        Optional<WorldActionRequestId> action = CatchMemoryPolicy.completedWorldAction(event);
        if (action.isPresent()) {
            return collectCatch(action.orElseThrow(), event.occurredAt(), into);
        }
        Optional<CoreEventMemoryPolicy.Observation> observed = CoreEventMemoryPolicy.observe(event);
        if (observed.isEmpty()) {
            return true;
        }
        UUID actorId = event.actorId().orElseThrow().value();
        ApiResult<AttributedResident> resident = residentAt.apply(actorId, event.occurredAt());
        if (waits(resident)) {
            return false;
        }
        if (resident.succeeded()) {
            CoreEventMemoryPolicy.Observation observation = observed.orElseThrow();
            UUID characterId = resident.value().orElseThrow().characterId();
            into.add(new Write(actorId, characterId, source(observation.sourceId(characterId, event.occurredAt()), event.occurredAt()),
                    observation.summary(observation.spot().flatMap(spot -> where(actorId, characterId, spot))),
                    observation.playerId(), observation.topic()));
        }
        return true;
    }

    /** The witness's own word for a spot; a place that cannot be worded is left to read "near me". */
    private Optional<String> where(UUID actorId, UUID characterId, CoreEventMemoryPolicy.Spot spot) {
        try {
            return Objects.requireNonNull(places.where(actorId, characterId, spot.x(), spot.y(), spot.z()), "where");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private boolean collectExchange(ExchangeRequestId exchange, List<Write> into) {
        ApiResult<CompletedTradeRecord> settled;
        try {
            settled = trades.completed(exchange);
        } catch (RuntimeException failure) {
            problem("exchange_read_" + failure.getClass().getSimpleName());
            return false;
        }
        if (!settled.succeeded()) {
            if (settled.outcome() == ApiOutcome.NOT_FOUND) {
                return true;
            }
            problem("exchange_read_" + settled.code());
            return false;
        }
        CompletedTradeRecord physical = settled.value().orElseThrow();
        if (!exchange.equals(physical.requestId())) {
            problem("exchange_receipt_mismatch");
            return false;
        }
        // Publication can follow durable settlement and even a character replacement.
        Instant completedAt = physical.completedAt();
        for (ExchangeMemoryPolicy.Perspective view : ExchangeMemoryPolicy.perspectives(physical)) {
            ApiResult<AttributedResident> resident = residentAt.apply(view.actorId(), completedAt);
            if (waits(resident)) {
                return false;
            }
            if (!resident.succeeded()) {
                continue;
            }
            Optional<String> counterpart = Optional.empty();
            Optional<UUID> counterpartActor = view.counterpartActor();
            if (counterpartActor.isPresent()) {
                ApiResult<AttributedResident> other = residentAt.apply(counterpartActor.orElseThrow(), completedAt);
                if (waits(other)) {
                    return false;
                }
                counterpart = other.value().map(AttributedResident::name);
            }
            UUID characterId = resident.value().orElseThrow().characterId();
            if (view.counterpartPlayer().isPresent()) {
                PlayerDealRecord deal = view.playerDeal(physical.requestId().value(), characterId, completedAt);
                ActorMemoryEntry fact = deal.asMemory();
                into.add(new Write(view.actorId(), characterId, fact.source(), fact.summary(), fact.counterpart(),
                        fact.topic(), Optional.of(deal)));
            } else {
                into.add(new Write(view.actorId(), characterId, source(view.sourceId(characterId, completedAt), completedAt),
                        view.summary(counterpart), view.counterpartPlayer(),
                        view.counterpartPlayer().map(ignored -> ExchangeMemoryPolicy.EXCHANGE_TOPIC)));
            }
        }
        return true;
    }

    /** A fisher's line for what a completed fishing caught; any other world action leaves nothing. */
    private boolean collectCatch(WorldActionRequestId action, Instant occurredAt, List<Write> into) {
        ApiResult<WorldActionReceipt> receipt;
        try {
            receipt = worldActions.receipt(action);
        } catch (RuntimeException failure) {
            problem("world_action_read_" + failure.getClass().getSimpleName());
            return false;
        }
        if (!receipt.succeeded()) {
            if (receipt.outcome() == ApiOutcome.NOT_FOUND) {
                return true;
            }
            problem("world_action_read_" + receipt.code());
            return false;
        }
        Optional<CatchMemoryPolicy.Catch> caught = CatchMemoryPolicy.of(receipt.value().orElseThrow());
        if (caught.isEmpty()) {
            return true;
        }
        CatchMemoryPolicy.Catch fished = caught.orElseThrow();
        ApiResult<AttributedResident> resident = residentAt.apply(fished.actorId(), occurredAt);
        if (waits(resident)) {
            return false;
        }
        if (resident.succeeded()) {
            UUID characterId = resident.value().orElseThrow().characterId();
            into.add(new Write(fished.actorId(), characterId, source(fished.sourceId(characterId, occurredAt), occurredAt),
                    fished.summary(), Optional.empty(), Optional.empty()));
        }
        return true;
    }

    private boolean waits(ApiResult<AttributedResident> resident) {
        if (resident.outcome() == ApiOutcome.UNAVAILABLE) {
            problem("attribution_" + resident.code());
            return true;
        }
        return false;
    }

    private static ActorMemorySource source(UUID sourceId, Instant occurredAt) {
        return new ActorMemorySource(sourceId, ActorMemorySource.Kind.OBSERVED_EVENT, occurredAt);
    }

    private void commit(List<Write> writes, EventCursor last) {
        inFlight = true;
        List<CompletableFuture<MemoryWriteResult>> admitted = new ArrayList<>(writes.size());
        try {
            for (Write write : writes) {
                admitted.add(Objects.requireNonNull(write.deal.isPresent()
                        ? memory.rememberDeal(write.deal.orElseThrow())
                        : memory.rememberObserved(write.actorId, write.characterId,
                                write.source, write.summary, write.aboutPlayer, write.topic), "write"));
            }
        } catch (RuntimeException failure) {
            inFlight = false;
            problem("memory_" + failure.getClass().getSimpleName());
            return;
        }
        CompletableFuture.allOf(admitted.toArray(CompletableFuture<?>[]::new))
                .thenCompose(ignored -> {
                    for (int index = 0; index < writes.size(); index++) {
                        if (writes.get(index).deal.isPresent()
                                && admitted.get(index).join() == MemoryWriteResult.SOURCE_CONFLICT) {
                            throw new IllegalStateException("Completed exchange facts conflict; cursor not advanced.");
                        }
                    }
                    return memory.saveCursor(CONSUMER_ID, new IngestionCursor(last.bootId(), last.sequence()));
                })
                .whenComplete((ignored, failure) -> committed(last, failure, writes, admitted));
    }

    private synchronized void committed(EventCursor last, Throwable failure, List<Write> writes,
                                        List<CompletableFuture<MemoryWriteResult>> admitted) {
        inFlight = false;
        if (state != State.READY) {
            return;
        }
        if (failure == null) {
            cursor = Optional.of(last);
            lastProblem = null;
            report(last, writes, admitted);
        } else {
            problem("store_" + rootCause(failure).getClass().getSimpleName());
        }
    }

    /** One operator line for a batch that stored or refused a memory; a batch of repeats alone is silent. */
    private void report(EventCursor last, List<Write> writes, List<CompletableFuture<MemoryWriteResult>> admitted) {
        int stored = 0;
        int aboutPlayers = 0;
        int known = 0;
        int refused = 0;
        for (int index = 0; index < writes.size(); index++) {
            MemoryWriteResult result = admitted.get(index).getNow(null);
            if (result == MemoryWriteResult.ACCEPTED) {
                stored++;
                Write write = writes.get(index);
                aboutPlayers += write.aboutPlayer.isPresent() ? 1 : 0;
                if (write.aboutPlayer.isPresent() && write.topic.isPresent()) {
                    try {
                        deeds.stored(write.actorId, write.aboutPlayer.orElseThrow(), write.topic.orElseThrow());
                    } catch (RuntimeException failure) {
                        // The memory is stored whether or not anybody is told.
                    }
                }
            } else if (result == MemoryWriteResult.DUPLICATE || result == MemoryWriteResult.SOURCE_CONFLICT) {
                // A repeat inside its window: storage holds that source, with these amounts or with others.
                known++;
            } else {
                refused++;
            }
        }
        if (stored > 0 || refused > 0) {
            logger.info("Event memories: stored=" + stored + " about_players=" + aboutPlayers + " known=" + known
                    + " refused=" + refused + " cursor=" + describe(last));
        }
    }

    /** Logs a problem once until a batch succeeds or the problem changes. */
    private void problem(String code) {
        if (!code.equals(lastProblem)) {
            lastProblem = code;
            logger.warning("Core event ingestion is waiting (" + code + "); it retries from the saved cursor.");
        }
    }

    /** Stops polling; a batch already in storage completes there and is not observed. */
    @Override
    public synchronized void close() {
        state = State.CLOSED;
    }

    private static String describe(EventCursor position) {
        return position.bootId() + ":" + position.sequence();
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** One memory to commit; the player and topic are present for a line that is about a player. */
    private record Write(UUID actorId, UUID characterId, ActorMemorySource source, String summary,
                         Optional<UUID> aboutPlayer, Optional<String> topic, Optional<PlayerDealRecord> deal) {
        private Write(UUID actorId, UUID characterId, ActorMemorySource source, String summary,
                      Optional<UUID> aboutPlayer, Optional<String> topic) {
            this(actorId, characterId, source, summary, aboutPlayer, topic, Optional.empty());
        }
    }
}
