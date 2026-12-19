package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.ResidentHoldPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementLeaving;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementStatus;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Requests conversation holds through {@code VillagerEngagementService}, Minds' only behavior request.
 *
 * <p>This is the one class that names the engagement API, keeping those optional types out of
 * dialogue code. It maps Villagers' outcomes onto {@link ResidentHoldPort.Status} and turns a
 * provider exception or linkage failure into {@code UNAVAILABLE}. {@code CONFLICT resident_busy},
 * which Villagers answers for a new hold while work it cannot interrupt (a pickup, a hand-over,
 * the walk home) is walking the resident, becomes {@code BUSY}. Villagers accepts a hold on a
 * resident at other work and reports through the engagement's status, from the moment the hold is
 * accepted, whether it has stopped yet, with a pending code while it has not; {@link #standing}
 * reads it. Since API 3.13 a status carries Villagers' end notice for a talk it ends of its own
 * accord ({@code VillagerEngagementLeaving}: its reason, the neighbour it goes to feed, when the
 * hold ends); {@link #leaving} passes it on unchanged in meaning, and reads a hold Villagers ended
 * with no notice as {@link ResidentHoldPort#HOLD_ENDED}.
 * API 3.17 keeps returning-home conversations open and removes the bedless guest sleep
 * exemption. It reports {@code day_over} only at actual sleep, including a night guard's
 * daytime sleep; Minds applies no schedule rule of its own.
 * Each hold names the speaking
 * player as focus so the resident faces them. Villagers alone decides what a hold does to the body;
 * Minds asks and releases, and never submits Core control or holds.
 *
 * <p>Every call checks the server thread and caller-owned availability before touching the
 * provider, so an off-thread or stale call never reaches {@code engagements()}. It retains only the
 * API reference; {@code VillagersServiceRegistration} owns registration and Paper removes it with
 * EpicAI-Minds' other services on disable.
 */
public final class VillagerConversationHolds implements ResidentHoldPort {
    /** Holder key identifying EpicAI-Minds to Villagers. */
    static final PluginKey HOLDER = new PluginKey("epicai-minds");
    /** Operator diagnostic reason recorded with each hold. */
    static final String REASON = "player_dialogue";
    /** Villagers' refusal code while its own uninterruptible work is walking the resident. */
    static final String BUSY_CODE = "resident_busy";

    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /** Retains the API and checks; construction performs no provider call. */
    public VillagerConversationHolds(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(focusEntityId, "focusEntityId");
        if (!serverThread.getAsBoolean()) {
            return Result.refused(Status.UNAVAILABLE, "server_thread_required");
        }
        try {
            if (!available.getAsBoolean()) {
                return Result.refused(Status.UNAVAILABLE, "villagers_unavailable");
            }
            ApiResult<VillagerEngagementId> result = api.engagements().engage(new VillagerEngagementRequest(
                    HOLDER, new ActorId(actorId), REASON, maxTicks, Optional.of(focusEntityId)));
            return switch (result.outcome()) {
                case ACCEPTED, SUCCESS -> Result.held(result.value().orElseThrow().value(), result.code());
                case CONFLICT -> Result.refused(
                        BUSY_CODE.equals(result.code()) ? Status.BUSY : Status.CONFLICT, result.code());
                case NOT_FOUND -> Result.refused(Status.NOT_FOUND, result.code());
                default -> Result.refused(Status.UNAVAILABLE, result.code());
            };
        } catch (RuntimeException | LinkageError failure) {
            return Result.refused(Status.UNAVAILABLE, "villagers_hold_failed");
        }
    }

    /** Reads active engagement evidence. An expired or unreadable hold cannot keep a proactive speaker present. */
    @Override
    public Optional<Standing> observedStanding(UUID holdId) {
        Objects.requireNonNull(holdId, "holdId");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) { return Optional.empty(); }
            var result = api.engagements().status(new VillagerEngagementId(holdId));
            if (!result.succeeded()) { return Optional.empty(); }
            VillagerEngagementStatus status = result.value().orElseThrow();
            if (!status.active()) { return Optional.empty(); }
            return Optional.of(status.effective() ? Standing.EFFECTIVE : Standing.pending(status.pendingCode().orElse("pending")));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** An unreadable status says nothing: the talk is not ended for want of an answer. */
    @Override
    public Optional<Leaving> leaving(UUID holdId) {
        Objects.requireNonNull(holdId, "holdId");
        if (!serverThread.getAsBoolean()) {
            return Optional.empty();
        }
        try {
            if (!available.getAsBoolean()) {
                return Optional.empty();
            }
            ApiResult<VillagerEngagementStatus> result = api.engagements().status(new VillagerEngagementId(holdId));
            if (!result.succeeded()) {
                return Optional.empty();
            }
            VillagerEngagementStatus status = result.value().orElseThrow();
            Optional<VillagerEngagementLeaving> notice = status.leaving();
            if (notice.isPresent()) {
                VillagerEngagementLeaving leaving = notice.orElseThrow();
                int grace = Math.clamp(leaving.graceTicks(), 0, Integer.MAX_VALUE);
                return Optional.of(new Leaving(leaving.reasonCode(),
                        Optional.ofNullable(leaving.forName()).filter(name -> !name.isBlank()),
                        leaving.endsAtTick(), grace));
            }
            return status.active() ? Optional.empty()
                    : Optional.of(new Leaving(HOLD_ENDED, Optional.empty(), status.expiresTick(), 0));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public boolean release(UUID holdId) {
        Objects.requireNonNull(holdId, "holdId");
        if (!serverThread.getAsBoolean()) {
            return false;
        }
        try {
            if (!available.getAsBoolean()) {
                return false;
            }
            ApiResult<VillagerEngagementStatus> result =
                    api.engagements().release(HOLDER, new VillagerEngagementId(holdId));
            return switch (result.outcome()) {
                // NOT_FOUND is a hold that already ended and aged out of Villagers' history.
                case ACCEPTED, SUCCESS, NOT_FOUND -> true;
                default -> false;
            };
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }
}
