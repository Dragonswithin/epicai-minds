package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.village.ResidentEncounterPort;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Encounter;
import ai.epic.minds.runtime.village.ResidentEncounterPort.Join;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterJoin;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Admits, verifies, renews and retires the original player's Villagers 6.5 membership on the server thread.
 * A foreign or stale token never supplies dialogue authority. Resident holds stay entirely under Villagers.
 */
final class VillagerEncounterParticipants implements ResidentEncounterPort.Participation {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    VillagerEncounterParticipants(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = api;
        this.serverThread = serverThread;
        this.available = available;
    }

    @Override public Optional<Join> join(Encounter encounter, UUID clicked, UUID player, int ticks) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) { return Optional.empty(); }
            return read(api.encounters().join(VillagerConversationHolds.HOLDER, new VillagerEncounterId(encounter.id()),
                    new ActorId(clicked), player, ticks)).filter(lease -> lease.matches(player, encounter));
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); }
    }

    @Override public boolean joined(Join original, int ticks) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) { return false; }
            var encounters = api.encounters();
            var result = ticks == 0 ? encounters.joinStatus(VillagerConversationHolds.HOLDER, original.id(), original.player())
                    : encounters.renewJoin(VillagerConversationHolds.HOLDER, original.id(), original.player(), ticks);
            return read(result).filter(original::equals).isPresent();
        } catch (RuntimeException | LinkageError unavailable) { return false; }
    }

    @Override public void leave(Join original) {
        try {
            if (serverThread.getAsBoolean() && available.getAsBoolean()) {
                api.encounters().leaveJoin(VillagerConversationHolds.HOLDER, original.id(), original.player());
            }
        } catch (RuntimeException | LinkageError unavailable) { /* The owner expires this same lease. */ }
    }

    private static Optional<Join> read(ApiResult<VillagerEncounterJoin> result) {
        if (result == null || !result.succeeded()) { return Optional.empty(); }
        return result.value().map(value -> {
            VillagerEncounter meeting = value.encounter();
            return new Join(value.joinId(), value.playerId(), meeting.encounterId().value(), meeting.first().actorId().value(),
                    meeting.first().identityId(), meeting.second().actorId().value(), meeting.second().identityId());
        });
    }
}
