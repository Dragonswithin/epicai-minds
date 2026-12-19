package ai.epic.minds.runtime.villagers;

import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.memory.VillageHistoryEvent;
import ai.epic.minds.runtime.ingest.VillageReplayPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerVillageEvent;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** API5 confirmed-publication adapter. All historical identity comes from the captured event, never current residents. */
public final class VillagerVillageHistory implements VillageReplayPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    public VillagerVillageHistory(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api); this.serverThread = Objects.requireNonNull(serverThread);
        this.available = Objects.requireNonNull(available);
    }

    @Override public Optional<Page> replay(Optional<IngestionCursor> after, int limit) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean() || limit < 1 || limit > PAGE_SIZE) return Optional.empty();
            var result = api.events().replayVillages(after.map(cursor -> new VillagerEventCursor(cursor.runId(), cursor.sequence())), limit);
            if (result == null || !result.succeeded() || result.value().isEmpty()) return Optional.empty();
            var page = result.value().orElseThrow();
            return Optional.of(new Page(page.sourceId(), page.events().stream().map(VillagerVillageHistory::capture).toList(),
                    new IngestionCursor(page.nextCursor().sourceId(), page.nextCursor().sequence()), page.oldestSequence(),
                    page.highWater(), page.gaps().stream().map(gap -> Gap.valueOf(gap.name())).collect(Collectors.toUnmodifiableSet())));
        } catch (RuntimeException | LinkageError invalid) { return Optional.empty(); }
    }

    private static VillageHistoryEvent capture(VillagerVillageEvent event) {
        boolean known = event.villageMembers().isPresent();
        Optional<VillageHistoryEvent.Projection> memory = Optional.empty();
        boolean kill = event.kind() == ai.epic.villagers.api.VillagerVillageEventKind.HOSTILE_KILLED;
        if (kill && event.killerProfile().isEmpty()) known = false;
        if (known) {
            var members = event.villageMembers().orElseThrow().stream()
                    .map(member -> new VillageHistoryEvent.Member(member.actorId().value(), member.characterId())).toList();
            memory = switch (event.kind()) {
                case ALARM_RAISED, ALARM_ENDED -> Optional.of(new VillageHistoryEvent.Projection(event.kind().name(),
                        Optional.empty(), Optional.empty(), Optional.empty(), event.raid(), members));
                case HOSTILE_KILLED -> Optional.of(new VillageHistoryEvent.Projection(event.kind().name(),
                        Optional.of(event.kill().orElseThrow().identityId()), Optional.of(event.killerProfile().orElseThrow().identityName()),
                        Optional.of(event.kill().orElseThrow().entityTypeKey()), false, members));
                default -> Optional.empty();
            };
        }
        return new VillageHistoryEvent(event.sourceId(), event.eventId(), event.worldId(), event.sequence(),
                event.villageKey(), event.kind().name(), event.occurredAt(), VillagePublicationDetails.capture(event), known, memory);
    }
}
