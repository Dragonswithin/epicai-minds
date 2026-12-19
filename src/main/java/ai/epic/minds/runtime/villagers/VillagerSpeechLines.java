package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.minds.runtime.dialogue.ResidentSpeechPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerSpeechService;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Has Villagers show a line over a resident's head, through its public speech service
 * ({@code speech()}), as the {@link ResidentSpeechPort} that a talk between residents
 * and a reply to a player both speak through.
 *
 * <p>The label over a resident is Villagers' own: it puts the line up for the asked time with
 * the original captured audience, and brings its usual label back afterwards.
 * It shows a line only for a resident in an encounter under way or under a hold of Minds', and
 * never over one of its own warnings. This adapter asks as the one holder Villagers allows,
 * keeps the time within Villagers' bounds, and sends nothing Villagers would refuse outright: a
 * blank line, one longer than {@link #maxCharacters} (Villagers does not shorten) or an empty
 * audience.
 *
 * <p>The caption trial requires Core23 and the matching Villagers private-label implementation:
 * uncaptured players, including new joins, remain outside the captured allowlist, and expired
 * labels cannot become visible again on restore. Minds never controls a label directly.
 * Every call needs the server thread and the same enabled Villagers API instance this adapter
 * was built with; a refusal or failure only means the overhead line is unavailable.
 */
public final class VillagerSpeechLines implements ResidentSpeechPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerSpeechLines(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    @Override
    public boolean say(UUID actorId, String text, int ticks, List<UUID> audience) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(text, "text");
        try {
            String line = text.strip();
            if (line.isEmpty() || line.length() > VillagerSpeechService.MAX_TEXT_LENGTH || audience.isEmpty()
                    || !serverThread.getAsBoolean() || !available.getAsBoolean()) {
                return false;
            }
            ApiResult<Long> said = api.speech().say(VillagerSpeechService.HOLDER, new ActorId(actorId), line,
                    Math.max(VillagerSpeechService.MIN_TICKS, Math.min(ticks, VillagerSpeechService.MAX_TICKS)),
                    Set.copyOf(audience));
            return said != null && said.succeeded();
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    @Override
    public int maxCharacters() {
        return VillagerSpeechService.MAX_TEXT_LENGTH;
    }
}
