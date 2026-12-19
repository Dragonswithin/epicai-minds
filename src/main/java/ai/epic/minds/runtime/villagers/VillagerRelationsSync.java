package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.dialogue.ResidentRelations;
import ai.epic.minds.runtime.dialogue.ResidentRelationsPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerRelationsService;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerStanding;
import java.util.List;
import java.time.Instant;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * {@link ResidentRelationsPort} over Villagers' public relations service ({@code relations()},
 * API 3.3): the roster's character ids, and one character's friends, pastimes and, from API 3.8,
 * its standing toward residents and players ({@link VillagerStanding}) stored as
 * {@link VillagerRelations}, which replace whatever it held. Pastimes map by name, the two lists
 * being the same five. Every call needs the server thread and the same enabled Villagers API
 * instance this adapter was built with; otherwise the roster is empty and a hand-over returns
 * {@code villagers_unavailable}. A bound Villagers refuses is returned as its code
 * ({@code friend_not_found}, {@code friend_is_self}, ...), and one that throws as {@code invalid}.
 */
public final class VillagerRelationsSync implements ResidentRelationsPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerRelationsSync(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public List<UUID> residents() {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return List.of();
            }
            return api.residents().residents().stream().map(VillagerResidentProfile::identityId).toList();
        } catch (RuntimeException | LinkageError failure) {
            return List.of();
        }
    }

    @Override
    public Optional<Instant> createdAt(UUID characterId) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return Optional.empty();
            }
            return api.residents().byIdentity(characterId)
                    .map(profile -> Instant.ofEpochMilli(profile.createdAtMillis()));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public String unknownMeetings(UUID characterId) {
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return "villagers_unavailable";
            }
            ApiResult<VillagerRelations> read = api.relations().get(characterId);
            if (read == null || read.value().isEmpty()) {
                return "relations_unreadable";
            }
            if (read.value().orElseThrow().metPlayers().isEmpty()) {
                return SET;
            }
            ApiResult<VillagerRelations> written = api.relations().set(VillagerRelationsService.HOLDER,
                    characterId, read.value().orElseThrow().withMetPlayers(Optional.empty()));
            return written != null && written.succeeded() ? SET : written == null ? "no_answer" : written.code();
        } catch (RuntimeException | LinkageError failure) {
            return "villagers_unavailable";
        }
    }

    @Override
    public String hand(UUID characterId, List<UUID> friends, List<ResidentRelations.Pastime> pastimes,
                       Standing standing, Optional<Set<UUID>> metPlayers) {
        Objects.requireNonNull(characterId, "characterId");
        Objects.requireNonNull(standing, "standing");
        try {
            if (!serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return "villagers_unavailable";
            }
            VillagerRelations relations = VillagerRelations.of(friends,
                    pastimes.stream().map(pastime -> VillagerPastime.valueOf(pastime.name())).toList(),
                    new VillagerStanding(Set.copyOf(standing.likedResidents()), Set.copyOf(standing.dislikedResidents()),
                            Set.copyOf(standing.likedPlayers()), Set.copyOf(standing.dislikedPlayers())))
                    .withMetPlayers(metPlayers);
            ApiResult<VillagerRelations> set = api.relations().set(VillagerRelationsService.HOLDER, characterId,
                    relations);
            return set != null && set.succeeded() ? SET : set == null ? "no_answer" : set.code();
        } catch (IllegalArgumentException invalid) {
            return "invalid";
        } catch (RuntimeException | LinkageError failure) {
            return "villagers_unavailable";
        }
    }
}
