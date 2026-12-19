package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.BlockActivityId;
import ai.epic.core.api.world.BlockActivityRead;
import ai.epic.core.api.world.BlockActivityRequest;
import ai.epic.core.api.world.BlockActivityState;
import ai.epic.core.api.world.BuildingSurvey;
import ai.epic.core.api.world.BuildingSurveyId;
import ai.epic.core.api.world.BuildingSurveyRequest;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.PlayerBlockActivity;
import ai.epic.core.api.world.WorldSurveyService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link CoreBlockActivity} against a stand-in for Core's world survey service: that a read
 * is asked for in this plugin's name around the given place of a loaded world; that a player Core
 * gives no id for is left out, so no account name is ever carried; that a refusal, an unloaded
 * world and a lost read come back as codes; and that Core's states map one to one. No Core runs.
 */
final class CoreBlockActivityTest {
    private static final UUID WORLD = new UUID(5, 5);
    private static final UUID GARRICK = new UUID(2, 1);
    private static final Instant NOON = Instant.parse("2026-11-14T12:00:00Z");

    private final Survey survey = new Survey();
    private final CoreBlockActivity blocks = new CoreBlockActivity(survey,
            world -> world.equals(WORLD) ? Optional.of("minecraft:overworld") : Optional.empty());

    @Test
    void aReadIsAskedInThisPluginsNameAndOnlyPlayersWithAnIdAreAnswered() {
        BlockActivityPort.Started started = blocks.start(WORLD, 100, 64, 200, 32, Duration.ofHours(2), 8);

        assertEquals(Optional.of(survey.id.value()), started.readId());
        BlockActivityRequest asked = survey.requests.getFirst();
        assertEquals("epicai-minds", asked.submitter().value());
        assertEquals("minecraft:overworld", asked.centre().worldKey());
        assertEquals(100, asked.centre().x());
        assertEquals(32, asked.radiusBlocks());
        assertEquals(Duration.ofHours(2), asked.since());

        survey.read = ApiResult.success(new BlockActivityRead(survey.id, BlockActivityState.COMPLETE, "read", List.of(
                new PlayerBlockActivity("Garrick_77", 12, 1, List.of("minecraft:oak_planks"), 101, 64, 199,
                        NOON.minusSeconds(60), NOON, Optional.of(GARRICK)),
                new PlayerBlockActivity("Nameless_9", 30, 0, List.of("minecraft:dirt"), 90, 64, 210,
                        NOON.minusSeconds(60), NOON, Optional.empty())), false, NOON));
        BlockActivityPort.Read read = blocks.read(survey.id.value()).orElseThrow();
        assertEquals(BlockActivityPort.State.COMPLETE, read.state());
        assertEquals(List.of(new BlockActivityPort.Work(GARRICK, 12, 1, List.of("minecraft:oak_planks"), 101, 64, 199,
                NOON.minusSeconds(60), NOON)), read.work(), "a player with no id is left out");
        assertTrue(read.toString().indexOf("Garrick_77") < 0, "and no account name is carried");
    }

    @Test
    void refusalsAnUnloadedWorldAndALostReadAreCodes() {
        assertEquals(new BlockActivityPort.Started(Optional.empty(), "world_not_loaded"),
                blocks.start(new UUID(6, 6), 0, 64, 0, 32, Duration.ofHours(1), 8));
        survey.refusal = ApiResult.failure(ApiOutcome.UNAVAILABLE, "block_log_unavailable", "No CoreProtect.");
        assertEquals(new BlockActivityPort.Started(Optional.empty(), "block_log_unavailable"),
                blocks.start(WORLD, 0, 64, 0, 32, Duration.ofHours(1), 8));
        survey.read = ApiResult.failure(ApiOutcome.NOT_FOUND, "block_activity_not_found", "Gone.");
        assertEquals(Optional.empty(), blocks.read(survey.id.value()));
        survey.read = ApiResult.success(new BlockActivityRead(survey.id, BlockActivityState.FAILED, "block_log_failed",
                List.of(), false, NOON));
        assertEquals(new BlockActivityPort.Read(BlockActivityPort.State.FAILED, "block_log_failed", List.of()),
                blocks.read(survey.id.value()).orElseThrow());
    }

    private static final class Survey implements WorldSurveyService {
        final BlockActivityId id = new BlockActivityId(new UUID(7, 7));
        final List<BlockActivityRequest> requests = new ArrayList<>();
        ApiResult<BlockActivityId> refusal;
        ApiResult<BlockActivityRead> read;

        @Override
        public ApiResult<BlockActivityId> readBlockActivity(BlockActivityRequest request) {
            requests.add(request);
            return refusal != null ? refusal : ApiResult.accepted(id);
        }

        @Override
        public ApiResult<BlockActivityRead> blockActivity(BlockActivityId readId) {
            return read;
        }

        @Override
        public ApiResult<ai.epic.core.api.world.BlockHistoryId> readBlockHistory(
                ai.epic.core.api.world.BlockHistoryRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<ai.epic.core.api.world.BlockHistoryRead> blockHistory(ai.epic.core.api.world.BlockHistoryId historyId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<BuildingSurveyId> surveyBuildings(BuildingSurveyRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<BuildingSurvey> buildingSurvey(BuildingSurveyId surveyId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<GroundReadId> readGround(GroundReadRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiResult<GroundRead> groundRead(GroundReadId readId) {
            throw new UnsupportedOperationException();
        }
    }
}
