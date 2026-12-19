package ai.epic.minds.runtime.ingest;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Decides what a resident remembers of a catch it fished (roadmap item 9; Core API 3.2's
 * {@code WorldActionKind.FISH}), as its own deed in one first-person line worded here, with no
 * model, no player and no topic, so that {@code TurnMemories} shows it among what the resident
 * lived through and it can speak of its fishing.
 *
 * <p>Core publishes a finished world action as a {@code WORLD_ACTION} event whose stable reference
 * is the request id ({@link #completedWorldAction}); what was caught is in that action's receipt,
 * read back from Core's {@code WorldActionService} by {@code CoreEventIngestion}. Only a
 * {@code FISH} receipt with something gained is remembered ({@link #of}): a fish as "I caught a cod
 * while fishing.", anything else as "I fished up a bowl.". A fisher may land many in a day, so a
 * memory's source id is made from the character, what was caught and the hour
 * ({@link Catch#sourceId}): the same catch within the hour is stored once and the rest are
 * duplicates of it. Pure and stateless.
 */
public final class CatchMemoryPolicy {
    /** The window within which the same catch by the same character is one memory. */
    static final long WINDOW_SECONDS = 3_600;
    private static final Set<String> FISH = Set.of("cod", "salmon", "tropical_fish", "pufferfish");

    private CatchMemoryPolicy() {
    }

    /** One catch, as the fisher remembers it. */
    public record Catch(UUID actorId, Map<String, Integer> caught) {
        public Catch {
            Objects.requireNonNull(actorId, "actorId");
            caught = Map.copyOf(caught);
            if (caught.isEmpty()) {
                throw new IllegalArgumentException("A catch has something in it.");
            }
        }

        /** The fisher's own line: what it caught, in plain words. */
        public String summary() {
            boolean fish = caught.keySet().stream().allMatch(key -> FISH.contains(path(key)));
            String what = caught.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(entry -> amount(entry.getKey(), entry.getValue())).collect(Collectors.joining(" and "));
            return fish ? "I caught " + what + " while fishing." : "I fished up " + what + ".";
        }

        /** The same character's same catch within one {@link #WINDOW_SECONDS} is one memory. */
        public UUID sourceId(UUID characterId, Instant occurredAt) {
            long window = Math.floorDiv(occurredAt.getEpochSecond(), WINDOW_SECONDS);
            String key = "epicai-minds/core-catch/" + characterId + "/"
                    + caught.keySet().stream().sorted().collect(Collectors.joining(",")) + "/" + window;
            return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The world action an event reports as completed, or empty for any other event. */
    public static Optional<WorldActionRequestId> completedWorldAction(CoreEvent event) {
        Objects.requireNonNull(event, "event");
        boolean done = event.kind() == CoreEventKind.WORLD_ACTION
                && event.detail().orElse(null) instanceof CoreEventDetail.RequestEnded ended
                && ended.family() == CoreEventDetail.RequestFamily.WORLD_ACTION && ended.completed();
        return done ? event.stableReference().flatMap(CatchMemoryPolicy::uuid).map(WorldActionRequestId::new)
                : Optional.empty();
    }

    /** What a completed world action caught, when it was a fishing that landed something. */
    public static Optional<Catch> of(WorldActionReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        if (receipt.kind() != WorldActionKind.FISH) {
            return Optional.empty();
        }
        Map<String, Integer> gained = receipt.inventoryDelta().entrySet().stream()
                .filter(entry -> entry.getValue() != null && entry.getValue() > 0)
                .collect(Collectors.toMap(entry -> entry.getKey().value(), Map.Entry::getValue, Integer::sum));
        return gained.isEmpty() ? Optional.empty() : Optional.of(new Catch(receipt.actorId().value(), gained));
    }

    private static String amount(String key, int count) {
        String words = path(key).replace('_', ' ');
        return count == 1 ? ("aeiou".indexOf(words.charAt(0)) >= 0 ? "an " : "a ") + words : count + " " + words;
    }

    private static String path(String key) {
        return key.substring(key.indexOf(':') + 1).toLowerCase(Locale.ROOT);
    }

    private static Optional<UUID> uuid(String text) {
        try {
            return Optional.of(UUID.fromString(text));
        } catch (IllegalArgumentException notAUuid) {
            return Optional.empty();
        }
    }
}
