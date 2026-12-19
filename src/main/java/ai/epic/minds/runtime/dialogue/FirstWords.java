package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Decides when a resident speaks first to a player, and keeps that within its bounds (roadmap item
 * 20; residents are to live and deal with players fully).
 *
 * <p>{@link #poll} runs once a second on the server thread while {@code dialogue.speaks-first} is
 * on, and looks for four things, each worded for the prompt as a bracketed stage direction that was
 * said by nobody. A player who may talk ({@code players}) has been looking at the same resident
 * within talking distance ({@code aimedAt}; in the plugin {@link PaperFirstWordSurroundings#lookedAt},
 * which is looser than the crosshair a chat line is addressed by) at two polls running without a word
 * ({@link #CAME_UP}); the prompt then reads that player's memories as for any turn, so a resident
 * greets a stranger as a stranger and a player it knows as one it knows. A player struck the
 * resident, or placed and broke blocks beside it ({@link #STRUCK}, {@link #BUILT}): told by
 * {@link #witnessed} when Core's journal leaves the resident such a memory, and spoken to while
 * that is still fresh ({@link #FRESH}). And it is night, or a hostile mob is about, while a player
 * stands near a resident ({@link #NIGHT}, {@link #DANGER}; read through {@link Surroundings}, from
 * Core). What happens next is {@link PlayerDialogueService#speakFirst}'s: a turn with no player line,
 * a brief hold, the line shown to the player and those in hearing, and nothing that takes the
 * player's chat unless they answer by a gesture.
 *
 * <p>Nothing is asked for a resident that Villagers reports asleep, in bed, absent, fleeing,
 * fighting, escaping harm, held by somebody, sheltering or travelling, one already talking with a
 * player, or a player already in a conversation. Bounds, each in code and shared by every kind:
 * one first word per resident per player each {@link #PAIR_REST}; at most
 * {@code dialogue.speaks-first-per-hour} on the whole server in any sixty minutes; and none within
 * {@link #ONE_AT_A_TIME} of the last nor while another is still being written
 * ({@link PlayerDialogueService#firstWordInFlight}), so that only one is under way at a time however
 * slow the provider is, and none at all from spend pacing's first step
 * ({@link PlayerDialogueService#pacingStep}, logged as skipped {@code pace_unasked}). A first word is
 * charged like a turn, to that player, the actor and the server, and the spend caps refuse it as
 * they would refuse the player's own line. One that the service refuses (the resident busy, a cap,
 * capacity) is not asked again for {@link #RETRY}. Each first word asked leaves one operator line,
 * {@code First word: outcome=<spoken|refused> code=<kind or refusal> player=<uuid> actor=<uuid>},
 * with nothing said in it. One that a bound here stopped leaves {@code First word: outcome=skipped
 * code=<reason> kind=<kind> player=<uuid> entity=<uuid>}, at most once for a player, a resident and
 * a reason each {@link #SKIP_REPORT}, so that a resident that stays silent says why; the reasons are
 * {@code not_resident}, {@code in_conversation}, {@code one_at_a_time}, {@code resident_quiet},
 * {@code resident_talking}, {@code pair_rest} and {@code hourly_limit}. Enabling leaves one line
 * with the bounds ({@link #startLine}). Each resident read near a player who may talk with it is
 * also handed to {@code nearby}, which in the plugin reads its stored sheet into memory
 * ({@link CharacterSheets#prefetch}), so that a first word or first line already carries the
 * character's persona; that asks no model. {@link #witnessed} may be called from any thread and only queues;
 * everything else is touched on the server thread only, and nothing blocks.
 */
public final class FirstWords {
    /** A player came up and looked at the resident without a word. */
    static final String CAME_UP = "[A visitor is nearby and looking your way.]";
    /** A player struck the resident a moment ago. */
    static final String STRUCK = "[They have just struck you, and have said nothing.]";
    /** A player placed and broke blocks beside the resident. */
    static final String BUILT = "[They have been placing and breaking blocks near you, and have said nothing to you.]";
    /** It is night and a player is out near the resident. */
    static final String NIGHT = "[Night has fallen, and they are out near you. They have said nothing yet.]";
    /** A hostile mob is about while a player is near the resident. */
    static final String DANGER = "[Hostile creatures are about, and they are near you. They have said nothing yet.]";
    /** The least time between two first words of one resident to one player. */
    static final Duration PAIR_REST = Duration.ofMinutes(10);
    /** The least time between any two first words on the server, so one is under way at a time. */
    static final Duration ONE_AT_A_TIME = Duration.ofSeconds(10);
    /** How long a first word the service refused is not asked again. */
    static final Duration RETRY = Duration.ofMinutes(1);
    /** How long a blow or building stays something to speak of. */
    static final Duration FRESH = Duration.ofSeconds(30);
    /** How often one reason a first word was skipped is reported for one player and resident. */
    static final Duration SKIP_REPORT = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);
    private static final Set<String> QUIET = Set.of("ABSENT", "FLEEING", "FIGHTING", "ESCAPING_HARM", "ENGAGED",
            "SHELTERING", "TRAVELLING");

    /**
     * What a resident near a player can be warned of, read on the server thread from Core.
     */
    public interface Surroundings {
        /** The resident bodies, by entity id, near this player for a warning, nearest first. */
        List<UUID> residentsNear(UUID playerId);

        /** {@link #NIGHT} or {@link #DANGER} when the resident with this Core actor id has cause to warn, else empty. */
        Optional<String> warning(UUID actorId);
    }

    private final PlayerDialogueService service;
    private final Supplier<Collection<UUID>> players;
    private final Function<UUID, Optional<UUID>> aimedAt;
    private final Function<UUID, ApiResult<VillagerMindContext>> residentByEntity;
    private final Function<UUID, Optional<UUID>> bodyOf;
    private final Surroundings surroundings;
    private final Consumer<VillagerMindContext> nearby;
    private final FirstWordSettings settings;
    private final Clock clock;
    private final Consumer<String> log;
    private final Map<UUID, UUID> aimedLast = new HashMap<>();
    private final Map<PairKey, Instant> notBefore = new java.util.concurrent.ConcurrentHashMap<>();
    private final Deque<Instant> lastHour = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<Deed> deeds = new ConcurrentLinkedQueue<>();
    private final Map<String, Instant> skipsReported = new HashMap<>();
    private Instant last = Instant.MIN;

    /**
     * @param players the online players who hold the talk permission, read at each poll
     * @param aimedAt the resident body this player is looking at within talking distance
     * @param residentByEntity Villagers' current resident for a body's entity UUID
     * @param bodyOf the body entity of the resident with this Core actor id
     * @param surroundings what residents near a player can be warned of
     * @param nearby told of each resident read near a player who may talk with it, so that its
     *     stored sheet is read into memory before a first word or a first line ({@link CharacterSheets#prefetch})
     * @param log receives the operator line of each first word asked
     */
    public FirstWords(PlayerDialogueService service, Supplier<Collection<UUID>> players,
                      Function<UUID, Optional<UUID>> aimedAt,
                      Function<UUID, ApiResult<VillagerMindContext>> residentByEntity,
                      Function<UUID, Optional<UUID>> bodyOf, Surroundings surroundings,
                      Consumer<VillagerMindContext> nearby, FirstWordSettings settings, Clock clock,
                      Consumer<String> log) {
        this.service = Objects.requireNonNull(service, "service");
        this.players = Objects.requireNonNull(players, "players");
        this.aimedAt = Objects.requireNonNull(aimedAt, "aimedAt");
        this.residentByEntity = Objects.requireNonNull(residentByEntity, "residentByEntity");
        this.bodyOf = Objects.requireNonNull(bodyOf, "bodyOf");
        this.surroundings = Objects.requireNonNull(surroundings, "surroundings");
        this.nearby = Objects.requireNonNull(nearby, "nearby");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
        service.onSilentOpeningEnd(this::restAfterSilence);
    }

    /** A player who stays silent can still click again, but the resident gives them its usual quiet interval. */
    void restAfterSilence(DialogueTarget target) {
        notBefore.put(new PairKey(target.actorId(), target.playerId()), clock.instant().plus(PAIR_REST));
    }

    private record PairKey(UUID actorId, UUID playerId) {
    }

    private record Deed(UUID actorId, UUID playerId, String stageDirection, Instant at) {
    }

    /**
     * Tells of a blow or building a resident has just remembered of a player, so that it may speak
     * of it. Any thread; only queued.
     *
     * @param struck true for a blow, false for blocks placed and broken beside it
     */
    public void witnessed(UUID actorId, UUID playerId, boolean struck) {
        if (settings.enabled()) {
            deeds.add(new Deed(Objects.requireNonNull(actorId, "actorId"), Objects.requireNonNull(playerId, "playerId"),
                    struck ? STRUCK : BUILT, clock.instant()));
        }
    }

    /** Looks for a first word that is due and within its bounds, and asks it. Server thread, once a second. */
    public void poll() {
        if (!settings.enabled()) {
            deeds.clear();
            return;
        }
        Instant now = clock.instant();
        Set<UUID> online;
        try {
            online = new HashSet<>(players.get());
        } catch (RuntimeException | LinkageError failure) {
            return;
        }
        for (Deed next = deeds.poll(); next != null; next = deeds.poll()) {
            Deed deed = next;
            if (online.contains(deed.playerId()) && !deed.at().plus(FRESH).isBefore(now)) {
                try {
                    bodyOf.apply(deed.actorId()).ifPresent(body -> attempt(deed.playerId(), body, deed.stageDirection(),
                            now));
                } catch (RuntimeException | LinkageError failure) {
                    // A deed whose resident cannot be read is not spoken of.
                }
            }
        }
        for (UUID player : online) {
            try {
                looked(player, now);
                warned(player, now);
            } catch (RuntimeException | LinkageError failure) {
                aimedLast.remove(player); // One player whose state could not be read stops nobody else's.
            }
        }
        aimedLast.keySet().retainAll(online);
        notBefore.values().removeIf(until -> !until.isAfter(now));
        skipsReported.values().removeIf(until -> !until.isAfter(now));
    }

    /** The operator line written when first words are switched on, with their bounds. */
    public static String startLine(FirstWordSettings settings, double talkBlocks) {
        return "First words: on per_hour=" + settings.perHour() + " pair_rest_minutes=" + PAIR_REST.toMinutes()
                + " one_at_a_time_seconds=" + ONE_AT_A_TIME.toSeconds() + " retry_minutes=" + RETRY.toMinutes()
                + " look_degrees=" + (int) PaperFirstWordSurroundings.LOOK_DEGREES + " talk_blocks=" + talkBlocks
                + " warn_blocks=" + (int) PaperFirstWordSurroundings.WARN_BLOCKS;
    }

    private void looked(UUID player, Instant now) {
        Optional<UUID> aimed = aimedAt.apply(player);
        if (aimed.isEmpty()) {
            aimedLast.remove(player);
            return;
        }
        UUID entity = aimed.orElseThrow();
        if (entity.equals(aimedLast.put(player, entity)) && attempt(player, entity, CAME_UP, now)) {
            aimedLast.remove(player);
        }
    }

    private void warned(UUID player, Instant now) {
        for (UUID entity : surroundings.residentsNear(player)) {
            ApiResult<VillagerMindContext> read = residentByEntity.apply(entity);
            if (read == null || !read.succeeded() || read.value().isEmpty()) {
                continue;
            }
            try {
                nearby.accept(read.value().orElseThrow());
            } catch (RuntimeException ignored) {
                // A sheet that cannot be fetched now is read when the resident is talked with.
            }
            Optional<String> warning = surroundings.warning(read.value().orElseThrow().actorId());
            if (warning.isPresent()) {
                attempt(player, entity, warning.orElseThrow(), now);
                return; // One resident warns a player at a time.
            }
        }
    }

    /** Asks one first word if every bound allows it; true when it was spoken. */
    private boolean attempt(UUID player, UUID entity, String stageDirection, Instant now) {
        if (service.inConversation(player)) {
            return skipped("in_conversation", player, entity, stageDirection, now);
        }
        if (service.pacingStep(player) >= ai.epic.minds.runtime.budget.SpendPacing.UNASKED) {
            // A first word is talk nobody asked for: pacing's first step sends none.
            return skipped("pace_unasked", player, entity, stageDirection, now);
        }
        if (now.isBefore(last.plus(ONE_AT_A_TIME)) || service.firstWordInFlight()) {
            // Ten seconds apart, and never while another is still being written, however slow the provider.
            return skipped("one_at_a_time", player, entity, stageDirection, now);
        }
        ApiResult<VillagerMindContext> read = residentByEntity.apply(entity);
        if (read == null || !read.succeeded() || read.value().isEmpty()) {
            return skipped("not_resident", player, entity, stageDirection, now);
        }
        VillagerMindContext resident = read.value().orElseThrow();
        PairKey pair = new PairKey(resident.actorId(), player);
        if (quiet(resident)) {
            return skipped("resident_quiet", player, entity, stageDirection, now);
        }
        if (service.talking(resident.actorId())) {
            return skipped("resident_talking", player, entity, stageDirection, now);
        }
        if (notBefore.getOrDefault(pair, Instant.MIN).isAfter(now)) {
            return skipped("pair_rest", player, entity, stageDirection, now);
        }
        while (!lastHour.isEmpty() && !lastHour.peekFirst().isAfter(now.minus(HOUR))) {
            lastHour.pollFirst();
        }
        if (lastHour.size() >= settings.perHour()) {
            return skipped("hourly_limit", player, entity, stageDirection, now);
        }
        String code = service.speakFirst(player, entity, stageDirection);
        boolean spoke = PlayerDialogueService.SPOKE_FIRST.equals(code);
        last = now;
        if (spoke) {
            lastHour.addLast(now);
        }
        notBefore.put(pair, now.plus(spoke ? PAIR_REST : RETRY));
        write("First word: outcome=" + (spoke ? "spoken code=" + kind(stageDirection) : "refused code=" + code)
                + " player=" + player + " actor=" + resident.actorId());
        return spoke;
    }

    /** Reports a first word a bound stopped, once a {@link #SKIP_REPORT} for each reason; always false. */
    private boolean skipped(String reason, UUID player, UUID entity, String stageDirection, Instant now) {
        String key = reason + '/' + player + '/' + entity;
        if (!skipsReported.getOrDefault(key, Instant.MIN).isAfter(now)) {
            skipsReported.put(key, now.plus(SKIP_REPORT));
            write("First word: outcome=skipped code=" + reason + " kind=" + kind(stageDirection) + " player=" + player
                    + " entity=" + entity);
        }
        return false;
    }

    private static String kind(String stageDirection) {
        return switch (stageDirection) {
            case CAME_UP -> "came_up";
            case STRUCK -> "struck";
            case BUILT -> "built";
            case NIGHT -> "night";
            case DANGER -> "danger";
            default -> "other";
        };
    }

    /** Whether Villagers reports the resident unable to stop and speak: asleep, away, in danger or held. */
    static boolean quiet(VillagerMindContext resident) {
        return resident.activity().map(activity -> activity.inBed() || "SLEEPING".equals(activity.phase())
                || QUIET.contains(activity.occupation())).orElse(true);
    }

    private void write(String line) {
        try {
            log.accept(line);
        } catch (RuntimeException ignored) {
            // A logger that fails must not change who speaks.
        }
    }
}
