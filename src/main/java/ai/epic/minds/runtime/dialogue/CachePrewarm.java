package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.runtime.ActorMindService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Warms the provider's prompt cache (Claude's, or a local llama.cpp slot's) when a player opens a
 * talk, so that the resident's role text, reply format and setting are cached before the player's
 * first line (roadmap item 45; asked whether to build it: "Build it, off by
 * default").
 *
 * <p>{@link PlayerDialogueService} calls {@link #opened} under its monitor, on the server thread, the
 * first time a player right-clicks into a session. The request is the one the first turn will make,
 * made by {@link TurnKnowledge#prewarm} and sent by {@link ActorMindService#prewarmDialogue}: the same
 * system text, schema and setting, ahead of a stage direction instead of a player's line, with no
 * memory, history or word of the player in it. Its result is never shown, kept or remembered. When
 * the first turn's prefix differs after all (the resident's sheet was written in between, it walked
 * and its village's paces changed, or its menu came or went), that turn simply writes the cache as it
 * would have without one.
 *
 * <p>Pre-warm limits: off unless {@code dialogue.prewarm-cache}; once for each session a player opens,
 * and only while that player has said nothing and no turn of theirs is out; one pre-warm in flight on
 * the server at a time; {@code dialogue.prewarm-per-hour} (default 60) on the whole server in any
 * sixty minutes; charged like a turn to that player, the actor and the server; and the first to go,
 * with the other unasked talk, under spend pacing ({@code spend_pace_unasked}). The plugin installs it
 * only with the local llama.cpp provider, whose slots keep their prompt's KV cache, or with Claude and
 * {@code inference.claude.prompt-caching}. A pre-warm never delays a
 * turn: {@link ActorMindService} lets a player's line run beside one.
 *
 * <p>Each attempt logs one operator line with no words: {@code Cache prewarm: outcome=sent player=<uuid>
 * actor=<uuid>}, or {@code outcome=skipped code=<in_flight|hourly_limit|unavailable>}; an hourly-limit
 * skip is logged at most once in {@link #SKIP_REPORT}. The request's own cost is on the budget's
 * {@code Model request: intent=DIALOGUE_PREWARM} line. State is this owner's and read only under the
 * service's monitor.
 */
final class CachePrewarm {
    /** What the pre-warm's turn says in place of a line, bracketed and said by nobody; never answered. */
    static final String STAGE_DIRECTION = "[A visitor has turned to you to talk and has not spoken yet.]";
    private static final Duration HOUR = Duration.ofHours(1);
    /** How often a pre-warm stopped by the hourly limit is reported. */
    static final Duration SKIP_REPORT = Duration.ofMinutes(10);

    private final CachePrewarmSettings settings;
    private final Clock clock;
    private final Consumer<String> log;
    private final Deque<Instant> lastHour = new ArrayDeque<>();
    private CompletableFuture<?> inFlight = CompletableFuture.completedFuture(null);
    private Instant limitReportedUntil = Instant.MIN;

    CachePrewarm(CachePrewarmSettings settings, Clock clock, Consumer<String> log) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** Whether opening a talk warms the cache at all. */
    boolean enabled() {
        return settings.enabled();
    }

    /**
     * Warms the cache for a session the player has just opened, when the bounds allow.
     *
     * @param menu reads what the resident may do for the player, as the first turn would
     * @param send hands a prompt to {@link ActorMindService#prewarmDialogue} for this session's binding
     */
    void opened(DialogueSession session, TurnKnowledge knowledge, Supplier<Optional<ActionMenu>> menu,
                java.util.function.Function<PlayerDialoguePrompt, CompletableFuture<LanguageModelResult>> send) {
        if (!settings.enabled() || session.playerSpoke || session.pending != null) {
            return;
        }
        attempt(session.target.playerId(), session.target.actorId(), () -> {
            Optional<ActionMenu> offered;
            try {
                offered = Objects.requireNonNull(menu.get(), "menu");
            } catch (RuntimeException unavailable) {
                offered = Optional.empty(); // As a turn would: the resident is offered nothing to do.
            }
            return send.apply(knowledge.prewarm(session, offered));
        });
    }

    /**
     * Sends one pre-warm through {@code send} when no other is in flight and the hour has room.
     *
     * @return whether it was sent
     */
    boolean attempt(UUID player, UUID actor, Supplier<CompletableFuture<?>> send) {
        Instant now = clock.instant();
        if (!inFlight.isDone()) {
            write("skipped code=in_flight", player, actor);
            return false;
        }
        while (!lastHour.isEmpty() && !lastHour.peekFirst().isAfter(now.minus(HOUR))) {
            lastHour.pollFirst();
        }
        if (lastHour.size() >= settings.perHour()) {
            if (!limitReportedUntil.isAfter(now)) {
                limitReportedUntil = now.plus(SKIP_REPORT);
                write("skipped code=hourly_limit", player, actor);
            }
            return false;
        }
        CompletableFuture<?> sent;
        try {
            sent = Objects.requireNonNull(send.get(), "prewarm");
        } catch (RuntimeException unavailable) {
            write("skipped code=unavailable", player, actor);
            return false;
        }
        lastHour.addLast(now);
        inFlight = sent;
        write("sent", player, actor);
        return true;
    }

    private void write(String outcome, UUID player, UUID actor) {
        log.accept("Cache prewarm: outcome=" + outcome + " player=" + player + " actor=" + actor);
    }
}
