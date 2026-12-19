package ai.epic.minds.runtime.villagers;

import ai.epic.minds.memory.IngestionCursor;
import ai.epic.minds.runtime.ingest.ResidentReplayPort;
import ai.epic.minds.runtime.ingest.VillageLifePort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerResidentEvent;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** Confirmed API4 resident pages only; historical recipients never come from today's roster. */
public final class VillagerResidentHistory implements ResidentReplayPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    public VillagerResidentHistory(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public Optional<Page> replay(Optional<IngestionCursor> after, int limit) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean() || limit < 1 || limit > PAGE_SIZE) {
                return Optional.empty();
            }
            var result = api.events().replay(after.map(cursor -> new VillagerEventCursor(cursor.runId(), cursor.sequence())), limit);
            if (result == null || !result.succeeded() || result.value().isEmpty()) return Optional.empty();
            var page = result.value().orElseThrow();
            if (page.events().stream().anyMatch(event -> !event.sourceId().equals(page.sourceId()))) return Optional.empty();
            return Optional.of(new Page(page.sourceId(), page.events().stream().map(this::entry).toList(),
                    new IngestionCursor(page.nextCursor().sourceId(), page.nextCursor().sequence()),
                    page.oldestSequence(), page.highWater(), page.gaps().stream()
                            .map(gap -> Gap.valueOf(gap.name())).collect(Collectors.toUnmodifiableSet())));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty(); // Current uncertainty authorizes neither memories nor a cursor.
        }
    }

    private Entry entry(VillagerResidentEvent event) {
        VillageLifePort.Kind kind = switch (event.kind()) {
            case DIED -> VillageLifePort.Kind.DIED;
            case REPLACED -> VillageLifePort.Kind.REPLACED;
            case STARVING -> VillageLifePort.Kind.STARVING;
            case AT_THE_EDGE -> VillageLifePort.Kind.AT_THE_EDGE;
            case FED -> VillageLifePort.Kind.FED;
            default -> null;
        };
        if (kind == null) return new Entry(event.sequence(), event.eventId(), event.worldId(), true, Optional.empty());
        if (event.villageMembers().isEmpty()) {
            return new Entry(event.sequence(), event.eventId(), event.worldId(), false, Optional.empty());
        }
        var who = event.resident();
        UUID excluded = kind == VillageLifePort.Kind.REPLACED
                ? event.predecessor().orElseThrow().identityId() : who.identityId();
        List<VillageLifePort.Witness> recipients = event.villageMembers().orElseThrow().stream()
                .filter(member -> !member.characterId().equals(excluded))
                .map(member -> new VillageLifePort.Witness(member.actorId().value(), member.characterId())).toList();
        var memory = new VillageLifePort.Happening("resident/" + event.sourceId() + "/" + event.eventId(), kind,
                who.villageKey(), Optional.of(who.identityId()), Optional.of(who.identityName()),
                kind == VillageLifePort.Kind.REPLACED ? event.predecessor().map(profile -> profile.identityName()) : Optional.empty(),
                kind == VillageLifePort.Kind.DIED ? event.deathCause() : Optional.empty(), false, event.occurredAt(), recipients);
        return new Entry(event.sequence(), event.eventId(), event.worldId(), true, Optional.of(memory));
    }
}
