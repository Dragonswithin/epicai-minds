package ai.epic.minds.core;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSummary;
import ai.epic.core.api.perception.HeardSound;
import ai.epic.core.api.perception.PerceptionService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Keeps a short memory of the notable sounds that actors near online players have heard.
 *
 * <p>Core's {@code perception().heard} keeps only the last {@value PerceptionService#HEARING_RETENTION_TICKS}
 * ticks, and starts listening for an actor on its first read. A single read when a conversation
 * starts would therefore hear almost nothing. {@link #poll}, run on the server thread more often
 * than that retention, keeps Core listening for up to {@code maxActors} actors within
 * {@code radiusBlocks} of the supplied listener points (online players). It copies each new
 * notable sound into a per-actor log that keeps {@link #RETAINED_TICKS} ticks and at most
 * {@link #MAX_SOUNDS_PER_ACTOR} distinct sounds. Footsteps, doors, chests, blocks breaking, hits, deaths,
 * shots, explosions, fuses, lightning and music are kept; other vibrations (flapping, splashes,
 * equipping, ...) are dropped. An actor no longer near a player is dropped after the
 * retention window, and Core stops listening a minute after the last read.
 *
 * <p>{@link #recent} answers the dialogue capture. Sounds repeated from one source
 * coalesce as they arrive into one entry with a count, so frequent footsteps take one of
 * the {@link #MAX_SOUNDS_PER_ACTOR} slots rather than pushing out rarer sounds. The log holds no Bukkit objects, loads no chunk, and is
 * confined to the server thread: every method must be called there.
 */
public final class ActorHearingLog {
    /** How long a heard sound stays available to dialogue: 60 seconds. */
    public static final long RETAINED_TICKS = 1_200;
    public static final int MAX_SOUNDS_PER_ACTOR = 16;
    private static final Map<String, String> NOTABLE = Map.ofEntries(
            Map.entry("minecraft:step", "footsteps"),
            Map.entry("minecraft:block_open", "a door or gate opening"),
            Map.entry("minecraft:block_close", "a door or gate closing"),
            Map.entry("minecraft:container_open", "a chest or barrel opening"),
            Map.entry("minecraft:container_close", "a chest or barrel closing"),
            Map.entry("minecraft:block_destroy", "a block breaking"),
            Map.entry("minecraft:entity_damage", "something being hit"),
            Map.entry("minecraft:entity_die", "something dying"),
            Map.entry("minecraft:projectile_shoot", "a shot being fired"),
            Map.entry("minecraft:explode", "an explosion"),
            Map.entry("minecraft:prime_fuse", "a fuse hissing"),
            Map.entry("minecraft:lightning_strike", "a lightning strike"),
            Map.entry("minecraft:note_block_play", "music"),
            Map.entry("minecraft:instrument_play", "music"));

    /**
     * One coalesced notable sound.
     *
     * @param description plain words for the sound, such as {@code an explosion}
     * @param sourceEntityId the entity that made it, when Core knew one
     * @param distanceBlocks distance from the actor's eyes at the newest occurrence
     * @param count how many times it was heard in the window
     * @param lastTick server tick of the newest occurrence
     * @param lastHeardAt wall-clock time of the newest occurrence
     */
    public record Heard(String description, Optional<UUID> sourceEntityId, double distanceBlocks, int count,
                        long lastTick, Instant lastHeardAt) {
        public Heard {
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(sourceEntityId, "sourceEntityId");
            Objects.requireNonNull(lastHeardAt, "lastHeardAt");
        }
    }

    private final EpicAiCoreApi api;
    private final Supplier<List<WorldPosition>> listenerPoints;
    private final LongSupplier currentTick;
    private final double radiusBlocks;
    private final int maxActors;
    private final Map<ActorId, Listening> listening = new HashMap<>();

    /** Retains collaborators only; nothing is read until the first poll. */
    public ActorHearingLog(EpicAiCoreApi api, Supplier<List<WorldPosition>> listenerPoints, LongSupplier currentTick,
                           double radiusBlocks, int maxActors) {
        this.api = Objects.requireNonNull(api, "api");
        this.listenerPoints = Objects.requireNonNull(listenerPoints, "listenerPoints");
        this.currentTick = Objects.requireNonNull(currentTick, "currentTick");
        if (!(radiusBlocks > 0 && radiusBlocks <= 64) || maxActors < 1 || maxActors > 256) {
            throw new IllegalArgumentException("Hearing radius must be in (0, 64] and actors 1..256.");
        }
        this.radiusBlocks = radiusBlocks;
        this.maxActors = maxActors;
    }

    /** Refreshes which actors are listened to and copies their new notable sounds. Server thread. */
    public void poll() {
        long now = currentTick.getAsLong();
        Set<ActorId> near = nearActors();
        for (ActorId actorId : near) {
            listening.computeIfAbsent(actorId, ignored -> new Listening()).lastNearTick = now;
        }
        listening.entrySet().removeIf(entry -> now - entry.getValue().lastNearTick > RETAINED_TICKS);
        for (Map.Entry<ActorId, Listening> entry : listening.entrySet()) {
            Listening log = entry.getValue();
            if (near.contains(entry.getKey())) {
                read(entry.getKey(), log);
            }
            log.sounds.values().removeIf(heard -> now - heard.lastTick() > RETAINED_TICKS);
        }
    }

    /** The actor's notable sounds of the window, newest first, coalesced by sound and source. Server thread. */
    public List<Heard> recent(ActorId actorId) {
        Listening log = listening.get(Objects.requireNonNull(actorId, "actorId"));
        if (log == null) {
            return List.of();
        }
        long now = currentTick.getAsLong();
        List<Heard> newestFirst = new ArrayList<>();
        for (Heard heard : log.sounds.values()) {
            if (now - heard.lastTick() <= RETAINED_TICKS) {
                newestFirst.addFirst(heard);
            }
        }
        return List.copyOf(newestFirst);
    }

    /** Existing bounded listener roster for other read-only hearing projections; no new world read. */
    public List<UUID> listeningActors() {
        return listening.keySet().stream().map(ActorId::value).sorted().toList();
    }

    /** Whether a Core game-event key is one this log keeps. */
    public static boolean notable(String gameEventKey) {
        return NOTABLE.containsKey(gameEventKey);
    }

    private Set<ActorId> nearActors() {
        Set<ActorId> near = new LinkedHashSet<>();
        for (WorldPosition point : listenerPoints.get()) {
            if (near.size() >= maxActors) {
                break;
            }
            ApiResult<List<ActorSummary>> found;
            try {
                found = api.actors().near(point, radiusBlocks, maxActors);
            } catch (RuntimeException failure) {
                continue;
            }
            if (found != null && found.succeeded()) {
                for (ActorSummary actor : found.value().orElseThrow()) {
                    if (near.size() >= maxActors) {
                        break;
                    }
                    near.add(actor.actorId());
                }
            }
        }
        return near;
    }

    private void read(ActorId actorId, Listening log) {
        ApiResult<List<HeardSound>> heard;
        try {
            heard = api.perception().heard(actorId, log.afterTick, 256);
        } catch (RuntimeException failure) {
            return;
        }
        if (heard == null || !heard.succeeded()) {
            return;
        }
        for (HeardSound sound : heard.value().orElseThrow()) {
            log.afterTick = Math.max(log.afterTick, sound.serverTick());
            String description = NOTABLE.get(sound.gameEventKey());
            if (description == null) {
                continue;
            }
            String key = description + "/" + sound.sourceEntityId().map(UUID::toString).orElse("");
            Heard prior = log.sounds.remove(key);
            log.sounds.put(key, new Heard(description, sound.sourceEntityId(), sound.distanceBlocks(),
                    prior == null ? 1 : prior.count() + 1, sound.serverTick(), sound.occurredAt()));
            if (log.sounds.size() > MAX_SOUNDS_PER_ACTOR) {
                log.sounds.remove(log.sounds.keySet().iterator().next());
            }
        }
    }

    /** Per-actor read position and retained notable sounds. */
    private static final class Listening {
        /** Coalesced sounds keyed by description and source, least recently heard first. */
        private final LinkedHashMap<String, Heard> sounds = new LinkedHashMap<>();
        private long afterTick = -1;
        private long lastNearTick;
    }
}
