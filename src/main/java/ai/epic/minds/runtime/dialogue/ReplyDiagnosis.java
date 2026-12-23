package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.llm.LanguageModelState;
import ai.epic.minds.memory.MemoryStorageState;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Explains why a player gets no reply from a resident: every rule a line has to pass, with what it
 * sees now and what satisfies it, and how the player's latest tries ended.
 *
 * <p>Each answer comes from the owner that decides it when somebody really talks: the participants
 * from {@link ParticipantCapture}, the caps from the spend budget
 * ({@link ActorMindService#explainSpend}), the room for one more conversation from
 * {@link ConversationAdmission#room}, the provider, the request bound and the database from
 * {@link ActorMindService#state}, and the past from {@link LastAttempts}. The checks stand in the
 * order a line meets them. A rule that stops every reply is told apart from one that only makes a
 * reply unlikely, such as a provider whose latest request failed.
 *
 * <p>It only reads: it opens no conversation, binds no memory, asks Villagers for no hold, sends no
 * request or message and logs nothing. What only such an act could tell stands in
 * {@link Answer#unknown}. No answer holds a word of a player or a resident. Server thread only,
 * because it reads the live world; {@code DialogueInstallation} composes it and drops it on close.
 */
public final class ReplyDiagnosis {
    private static final String UNAVAILABLE = "dialogue_target_unavailable";
    private static final String NO_GENERATION = "dialogue_generation_unavailable";
    private static final String NO_RECALL = "dialogue_recall_unavailable";
    /** Villagers' daily phase of a resident that sleeps, by day for a night guard. */
    private static final String SLEEPING = "SLEEPING";
    private final PlayerDialogueService dialogue;
    private final ActorMindService minds;
    private final PlayerDialogueSettings settings;
    private final Participants participants;
    private final Function<UUID, ApiResult<VillagerMindContext>> byActor;
    private final Function<UUID, ApiResult<VillagerMindContext>> byEntity;
    private final Function<UUID, Optional<UUID>> bodies;

    /** The walk through the participants' rules, as {@link PaperPlayerDialogue#examine} makes it. */
    @FunctionalInterface
    interface Participants {
        ParticipantCapture.Examination examine(UUID playerId, UUID entityId, boolean needsSight);
    }

    /**
     * Retains the owners it asks; construction reads nothing.
     *
     * @param byActor Villagers' current resident for a Core actor id
     * @param byEntity Villagers' current resident for a body's entity UUID
     * @param bodies the entity of an actor's bound body; empty when it has none
     */
    ReplyDiagnosis(PlayerDialogueService dialogue, ActorMindService minds, PlayerDialogueSettings settings,
                   Participants participants, Function<UUID, ApiResult<VillagerMindContext>> byActor,
                   Function<UUID, ApiResult<VillagerMindContext>> byEntity, Function<UUID, Optional<UUID>> bodies) {
        this.dialogue = Objects.requireNonNull(dialogue, "dialogue");
        this.minds = Objects.requireNonNull(minds, "minds");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.participants = Objects.requireNonNull(participants, "participants");
        this.byActor = Objects.requireNonNull(byActor, "byActor");
        this.byEntity = Objects.requireNonNull(byEntity, "byEntity");
        this.bodies = Objects.requireNonNull(bodies, "bodies");
    }

    /** A diagnosis that asks the installed owners of one plugin; it reads nothing yet. */
    public static ReplyDiagnosis of(PlayerDialogueService dialogue, ActorMindService minds, PlayerDialogueSettings settings,
                                    PaperPlayerDialogue participants, Function<UUID, ApiResult<VillagerMindContext>> byActor,
                                    Function<UUID, ApiResult<VillagerMindContext>> byEntity, PaperTalkGestures gestures) {
        return new ReplyDiagnosis(dialogue, minds, settings, participants::examine, byActor, byEntity, gestures::residentBody);
    }

    /**
     * One rule a line has to pass.
     *
     * @param rule its name, or the configuration key that sets it
     * @param certain for a rule that is not met, whether it stops every reply; false when it only makes one unlikely
     * @param seen what it saw, in words with units
     * @param needs what satisfies it
     * @param code the stable code a line would end with, for a rule that is not met
     * @param clearsAt when time alone satisfies it, as far as that is known
     */
    public record Check(String rule, boolean met, boolean certain, String seen, String needs, Optional<String> code,
                        Optional<Instant> clearsAt) {
    }

    /**
     * What was found for one player and one resident.
     *
     * @param body the entity of the resident's body, which the tries name; empty when none is bound
     * @param checks every rule reached, in the order a line meets them
     * @param unknown what these reads cannot tell, each as one sentence
     * @param tries how the player's latest tries with any resident ended; empty when none is remembered
     */
    public record Answer(VillagerMindContext resident, Optional<UUID> body, List<Check> checks, List<String> unknown,
                         Optional<LastAttempts.Tries> tries) {
        public Answer {
            checks = List.copyOf(checks);
            unknown = List.copyOf(unknown);
        }

        /** The first rule that stops every reply, else the first that makes one unlikely; empty when all are met. */
        public Optional<Check> obstacle() {
            return checks.stream().filter(check -> !check.met() && check.certain()).findFirst()
                    .or(() -> checks.stream().filter(check -> !check.met()).findFirst());
        }
    }

    /** How busy the conversations are. */
    public record Talks(int open, int pendingTurns) {
    }

    /** How many players are in conversations and how many turns are under way now. Any thread. */
    public Talks talks() {
        ConversationAdmission.Talks now = dialogue.admission.talks();
        return new Talks(now.open(), now.pendingTurns());
    }

    /**
     * The resident of this player's latest try without a reply, or else of the latest try at all, while
     * the body it was meant for is still a resident's; its Core actor id.
     */
    public Optional<UUID> lastResident(UUID playerId) {
        return dialogue.attempts.of(playerId).map(tries -> tries.unanswered().orElse(tries.latest()))
                .flatMap(attempt -> byEntity.apply(attempt.entityId()).value()).map(VillagerMindContext::actorId);
    }

    /** Checks every rule for a line from this player to this resident; a failure says why Villagers cannot name it. */
    public ApiResult<Answer> explain(UUID playerId, UUID actorId) {
        ApiResult<VillagerMindContext> read = byActor.apply(actorId);
        if (!read.succeeded()) {
            return ApiResult.failure(read.outcome(), read.code(), "EpicAI-Villagers cannot name this resident.");
        }
        VillagerMindContext resident = read.value().orElseThrow();
        Optional<UUID> body = bodies.apply(actorId);
        ConversationAdmission.Room room = dialogue.admission.room(playerId, actorId, resident.characterId());
        ActorMindService.State state = minds.state();
        List<Check> checks = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        participants(participants.examine(playerId, body.orElse(null), !room.open()), checks, unknown);
        checks.add(minds.explainSpend(playerId, actorId)
                .map(refusal -> new Check(refusal.rule(), false, true, refusal.seen(), "no more than " + refusal.allowed()
                        + ". " + ReplyCodes.of(refusal.code()).remedy(), Optional.of(refusal.code()), refusal.clearsAt()))
                .orElseGet(() -> met("spend_caps", "room for one more line under every cap and the month's pacing",
                        "every cap under budget and the month's pacing")));
        rooms(room, dialogue.admission.talks(), checks);
        day(resident, checks, unknown);
        provider(state, checks);
        database(state.storage(), checks);
        checks.add(check("conversation_open", room.open(), false, room.open() ? "opened by the player"
                        : "not opened; a chat line of the player's goes to public chat",
                "a right-click on the resident, or /reply <resident name>, before the line", "dialogue_not_open"));
        unknown.add("Whether EpicAI-Villagers would let the resident stop what it is doing, such as raid duty: it decides "
                + "that when a conversation asks it to.");
        unknown.add("Whether the model would answer: no request is sent to find out.");
        return ApiResult.success(new Answer(resident, body, checks, unknown, dialogue.attempts.of(playerId)));
    }

    private static void participants(ParticipantCapture.Examination examined, List<Check> checks, List<String> unknown) {
        ParticipantCapture.Finding last = null;
        for (ParticipantCapture.Finding finding : examined.findings()) {
            checks.add(check(finding.rule(), finding.met(), true, finding.seen(), finding.needs(),
                    "dialogue_enabled".equals(finding.rule()) ? "dialogue_disabled" : UNAVAILABLE));
            last = finding;
        }
        if (examined.refusal().isEmpty()) {
            return;
        }
        if (last == null || last.met()) { // The walk failed between two rules instead of at one.
            checks.add(check("participants_readable", false, true, examined.refusal().orElseThrow(),
                    "a player and a resident that can both be read", UNAVAILABLE));
        }
        unknown.add("The rules for the player's and the resident's bodies that come after the first one not met.");
    }

    private void rooms(ConversationAdmission.Room room, ConversationAdmission.Talks talks, List<Check> checks) {
        checks.add(check("conversation_room", room.refusal().isEmpty(), true,
                room.withResident() + " of " + settings.maxPlayersPerResident() + " players with this resident, " + talks.open()
                        + " of " + settings.maxSessions() + " conversations on the server",
                "a place under dialogue.max-players-per-resident and dialogue.max-sessions, with a resident that is not "
                        + "just saying goodbye", room.refusal().orElse("")));
        checks.add(check("previous_line", !room.awaiting(), true, room.awaiting() ? "still being answered" : "none is waiting",
                "the reply to the player's previous line", "dialogue_turn_pending"));
        checks.add(check("dialogue.max-pending-turns", talks.pendingTurns() < settings.maxPendingTurns(), true,
                talks.pendingTurns() + " of " + settings.maxPendingTurns() + " lines being answered",
                "fewer lines being answered than the limit", "dialogue_turn_capacity"));
    }

    /** A sleeping resident is not refused at once: it opens the talk and soon takes its leave. */
    private static void day(VillagerMindContext resident, List<Check> checks, List<String> unknown) {
        if (resident.activity().isEmpty()) {
            unknown.add("Whether the resident is asleep: EpicAI-Villagers answered " + resident.activityCode() + ".");
            return;
        }
        VillagerMindContext.Activity activity = resident.activity().orElseThrow();
        checks.add(check("resident_awake", !SLEEPING.equals(activity.phase()), false,
                "phase " + activity.phase() + (activity.onDuty() ? ", on duty" : ", off duty") + (activity.inBed() ? ", in bed" : ""),
                "its waking hours; asleep it says goodbye within seconds and then refuses for about a minute",
                "dialogue_resident_left_day_over"));
    }

    private static void provider(ActorMindService.State state, List<Check> checks) {
        checks.add(check("inference.max-pending-requests", !state.closed() && state.pendingRequests() < state.maxPendingRequests(),
                true, state.closed() ? "the plugin is shutting down"
                        : state.pendingRequests() + " of " + state.maxPendingRequests() + " requests under way",
                "fewer requests under way than the limit", NO_GENERATION));
        if (state.models().isEmpty()) {
            checks.add(check("inference.mode", false, true, "no provider is selected",
                    "claude or local-chat with its settings, and a restart", NO_GENERATION));
            return;
        }
        LanguageModelState model = state.models().getLast(); // A player's own line goes to the model for player turns.
        checks.add(check("provider_queue", !model.closed() && !model.full(), true, model.closed() ? "closed"
                        : model.running() + " of " + model.maxConcurrent() + " requests running, " + model.waiting() + " of "
                                + model.queueCapacity() + " waiting",
                "a free place under the provider's max-concurrent-requests or queue-capacity",
                model.closed() ? "model_closed" : "model_queue_full"));
        checks.add(model.failing() ? model.lastFailure().map(failure -> check("provider_answers", false, false,
                        failure.code() + " " + failure.since().toSeconds() + " seconds ago, and no usable reply since",
                        ReplyCodes.of(failure.code()).remedy(), failure.code())).orElseThrow()
                : met("provider_answers", model.sinceLastAnswer().map(age -> "last usable reply " + age.toSeconds()
                        + " seconds ago").orElse("no request has ended since the start"), "a usable reply to the latest request"));
    }

    private static void database(MemoryStorageState storage, List<Check> checks) {
        checks.add(check("memory.max-pending-operations", !storage.closed() && storage.pending() < storage.capacity(), true,
                storage.closed() ? "the storage worker has stopped"
                        : storage.pending() + " of " + storage.capacity() + " database operations waiting or running",
                "fewer operations than the limit", NO_RECALL));
        checks.add(storage.failing() ? storage.lastFailure().map(failure -> check("database_answers", false, false,
                        failure.kind() + " at " + toSecond(failure.at()) + ", and no success since",
                        "a database that answers again", NO_RECALL)).orElseThrow()
                : met("database_answers", storage.lastSuccessAt().map(at -> "last success at " + toSecond(at))
                        .orElse("no operation has ended since the start"), "success of the latest operation"));
    }

    /** Fractions of a second say nothing to a reader; the text of an instant is UTC. */
    private static Instant toSecond(Instant moment) {
        return moment.truncatedTo(ChronoUnit.SECONDS);
    }

    private static Check met(String rule, String seen, String needs) {
        return check(rule, true, true, seen, needs, "");
    }

    /** @param code what a line would end with; kept only when the rule is not met */
    private static Check check(String rule, boolean met, boolean certain, String seen, String needs, String code) {
        return new Check(rule, met, certain, seen, needs, met ? Optional.empty() : Optional.of(code), Optional.empty());
    }
}
