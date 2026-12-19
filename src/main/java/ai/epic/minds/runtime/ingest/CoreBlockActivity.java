package ai.epic.minds.runtime.ingest;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.BlockActivityId;
import ai.epic.core.api.world.BlockActivityRead;
import ai.epic.core.api.world.BlockActivityRequest;
import ai.epic.core.api.world.PlayerBlockActivity;
import ai.epic.core.api.world.WorldSurveyService;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * {@link BlockActivityPort} over EpicAI-Core's block-log read ({@code WorldSurveyService}, API
 * 2.108, with each player's id since 2.122).
 *
 * <p>A player Core cannot give an id for is left out of the answer: the account name Core also
 * reports is never read here, so no name of a player's account can reach a memory or a request.
 * Core's own bounds apply (one read of this plugin at a time, five seconds between reads, 32
 * blocks, 30 days, eight players); its refusals come back as their codes. The world's key is
 * looked up by the supplied function. Server thread only, as Core's calls are; a Core failure or
 * exception becomes a code and is never thrown.
 */
public final class CoreBlockActivity implements BlockActivityPort {
    private static final PluginKey SUBMITTER = new PluginKey("epicai-minds");

    private final WorldSurveyService survey;
    private final Function<UUID, Optional<String>> worldKey;

    /**
     * @param survey Core's world survey service
     * @param worldKey the namespaced key of the loaded world with this id, or empty when none is loaded
     */
    public CoreBlockActivity(WorldSurveyService survey, Function<UUID, Optional<String>> worldKey) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.worldKey = Objects.requireNonNull(worldKey, "worldKey");
    }

    @Override
    public Started start(UUID worldId, double x, double y, double z, int radiusBlocks, Duration since,
                         int maximumPlayers) {
        try {
            Optional<String> key = worldKey.apply(worldId);
            if (key.isEmpty()) {
                return new Started(Optional.empty(), "world_not_loaded");
            }
            ApiResult<BlockActivityId> started = survey.readBlockActivity(new BlockActivityRequest(SUBMITTER,
                    new WorldPosition(worldId, key.orElseThrow(), x, y, z, 0f, 0f), radiusBlocks, since,
                    maximumPlayers));
            return started.value().map(id -> new Started(Optional.of(id.value()), started.code()))
                    .orElseGet(() -> new Started(Optional.empty(), started.code()));
        } catch (RuntimeException | LinkageError failure) {
            return new Started(Optional.empty(), "block_activity_failed");
        }
    }

    @Override
    public Optional<Read> read(UUID readId) {
        try {
            ApiResult<BlockActivityRead> result = survey.blockActivity(new BlockActivityId(readId));
            return result.value().map(read -> new Read(switch (read.state()) {
                case READING -> State.READING;
                case COMPLETE -> State.COMPLETE;
                case FAILED -> State.FAILED;
            }, read.detail(), work(read.players())));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.of(new Read(State.FAILED, "block_activity_failed", List.of()));
        }
    }

    private static List<Work> work(List<PlayerBlockActivity> players) {
        return players.stream().filter(player -> player.playerId().isPresent())
                .map(player -> new Work(player.playerId().orElseThrow(), player.placed(), player.broken(),
                        player.commonBlockKeys(), player.centreX(), player.centreY(), player.centreZ(), player.first(),
                        player.last()))
                .toList();
    }
}
