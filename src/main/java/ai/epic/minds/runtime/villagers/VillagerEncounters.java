package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterCause;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Reads the encounters Villagers starts between residents, through its public encounter service
 * ({@code encounters()}), as the {@link ResidentEncounterPort} a village talk listens to.
 *
 * <p>Villagers decides which two residents stop together, holds them itself and ends the
 * encounter when it will; this adapter starts none. {@link #current} projects each encounter
 * under way into plain identifiers and the ticks it has left by the server's own tick. A trade
 * between residents is reported once its bargain has ended, with how it ended
 * ({@link VillagerDealProjection}); while Core is still moving the goods, and when the exchange
 * failed, it is left out. Villagers adds occasions for an encounter as it grows, and one this
 * build has no words for is left out as well: those two are given no words and every other
 * encounter is still reported.
 * {@link #extend} asks, as the one holder Villagers allows, that an encounter last a given time
 * from now: Villagers moves an encounter's end later by a number of ticks and caps the whole at
 * {@link VillagerEncounterService#MAX_ENCOUNTER_TICKS} from its start, so the adapter asks only for
 * the difference, asks for nothing when the encounter already lasts long enough, and reports what
 * Villagers granted, which may be less.
 *
 * <p>Every call needs the server thread and the same enabled Villagers API instance this adapter
 * was built with. Otherwise, and whenever Villagers refuses or fails, there are no encounters and
 * no extension, which only ever means residents are not given words.
 */
public final class VillagerEncounters implements ResidentEncounterPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;
    private final LongSupplier currentTick;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     * @param currentTick the server's current tick, the clock Villagers ends encounters by
     */
    public VillagerEncounters(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available,
                              LongSupplier currentTick) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
        this.currentTick = Objects.requireNonNull(currentTick, "currentTick");
    }

    @Override
    public List<Encounter> current() {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return List.of();
            }
            ApiResult<List<VillagerEncounter>> current = api.encounters().current();
            if (current == null || !current.succeeded()) {
                return List.of();
            }
            long now = currentTick.getAsLong();
            List<Encounter> projected = new ArrayList<>();
            for (VillagerEncounter encounter : current.value().orElseThrow()) {
                Optional<Cause> cause = cause(encounter.cause());
                if (cause.isEmpty()) {
                    continue;
                }
                Optional<Deal> deal = cause.orElseThrow() == Cause.TRADE
                        ? VillagerDealProjection.ended(encounter) : Optional.empty();
                if (cause.orElseThrow() == Cause.TRADE && deal.isEmpty()) {
                    continue; // Not ended yet, or it failed: nothing to put words to.
                }
                projected.add(new Encounter(encounter.encounterId().value(), encounter.first().actorId().value(),
                        encounter.first().identityId(), encounter.second().actorId().value(),
                        encounter.second().identityId(), cause.orElseThrow(), ticks(encounter.ticksLeft(now)), deal));
            }
            return List.copyOf(projected);
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    @Override
    public OptionalInt extend(UUID encounterId, int ticks) {
        Objects.requireNonNull(encounterId, "encounterId");
        try {
            if (ticks < 1 || !serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return OptionalInt.empty();
            }
            VillagerEncounterService encounters = api.encounters();
            VillagerEncounterId id = new VillagerEncounterId(encounterId);
            ApiResult<VillagerEncounter> found = encounters.get(id);
            if (found == null || !found.succeeded()) {
                return OptionalInt.empty();
            }
            long now = currentTick.getAsLong();
            long left = found.value().orElseThrow().ticksLeft(now);
            if (left >= ticks) {
                return OptionalInt.of(ticks(left)); // It already lasts long enough: nothing is asked.
            }
            ApiResult<VillagerEncounter> extended = encounters.extend(VillagerEncounterService.HOLDER, id,
                    (int) Math.min(ticks - left, VillagerEncounterService.MAX_ENCOUNTER_TICKS));
            return extended != null && extended.succeeded()
                    ? OptionalInt.of(ticks(extended.value().orElseThrow().ticksLeft(now))) : OptionalInt.empty();
        } catch (RuntimeException | LinkageError failure) {
            return OptionalInt.empty();
        }
    }

    /**
     * Why the two stopped, in this plugin's words; empty for an occasion Villagers has and this build
     * does not. The last branch is what keeps a newer Villagers from breaking the read: without it a
     * new occasion fails the whole switch, and {@link #current} would answer that by reporting no
     * encounter at all for as long as one of that kind was under way.
     */
    private static Optional<Cause> cause(VillagerEncounterCause cause) {
        return switch (cause) {
            case PASSING -> Optional.of(Cause.PASSING);
            case AT_FEATURE -> Optional.of(Cause.AT_FEATURE);
            case HAND_OVER -> Optional.of(Cause.HAND_OVER);
            case TRADE -> Optional.of(Cause.TRADE);
            default -> Optional.empty();
        };
    }

    private static int ticks(long left) {
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, left));
    }
}
