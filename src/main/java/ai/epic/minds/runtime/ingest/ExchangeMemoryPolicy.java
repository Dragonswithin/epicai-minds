package ai.epic.minds.runtime.ingest;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.PlayerDealRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Decides what each party to a settled Core exchange remembers of it.
 *
 * <p>Only {@code exchange_completed} counts, and the facts come from Core's
 * {@link CompletedTradeRecord}, never from an offer, a price or the Villagers wishlist: a rejected
 * or unconfirmed exchange leaves no memory, so a resident cannot recall a payment that did not
 * happen. Each actor party gets its own line; a player or provider party remembers nothing here.
 * The lines are fixed facts, not model output, and carry no coordinates. A line about an exchange
 * with a player names nobody: it calls the player {@link ActorMemoryEntry#UNNAMED_PLAYER}, and
 * who that was is said when the memory is read.
 *
 * <p>Every line is the character's own memory with the other party as the one who acted: "Mara
 * bought 6 bread from me for 2 emerald", never "I gave Mara 6 bread and got 2 emerald in return".
 * A model that is asked about a line whose subject is the character itself takes the one it is
 * talking with for the doer and tells the trade the wrong way round, whatever the role text says of
 * whose memory it is; with the other party as the subject it tells it as it happened, as it does a
 * blow ("A player attacked me."). Emeralds on one side alone make that side the price, so the line
 * reads as a sale or a purchase; anything else is a swap, and a hand-over with nothing in return a
 * gift.
 *
 * <p>{@link #pleasing} says whether a stored line is one in which the character came by something,
 * a sale, a purchase, a swap or a present to it, so that {@code LingeringMood} can leave it in good
 * spirits for a while; a present it gave away is not one.
 *
 * <p>Repeats coalesce like {@link CoreEventMemoryPolicy}: a source id hashes the character, the
 * counterpart, the items each way and a 30-minute window, so a resident fed by the same neighbour
 * through a shift keeps one line rather than losing older memories to it, while a different item
 * or person is its own memory. This class is pure and stateless.
 */
public final class ExchangeMemoryPolicy {
    private static final long WINDOW_SECONDS = 1800;
    /** The lines of {@link Perspective#summary} in which the character came by something. */
    private static final Pattern CAME_BY = Pattern.compile(
            ".+ (?:gave me .+|bought .+ from me for .+|sold me .+ for .+|traded me .+ for (?:my )?.+|traded with me)\\.");
    /** The stored topic of an exchange with a player. */
    public static final String EXCHANGE_TOPIC = "trade";
    private static final int MAX_ITEMS_NAMED = 3;

    private ExchangeMemoryPolicy() {
    }

    /**
     * What one actor party did in one exchange.
     *
     * @param actorId the Core actor UUID remembering it
     * @param counterpart the other party
     * @param gave items this party handed over
     * @param got items this party received
     */
    public record Perspective(UUID actorId, ExchangeParty counterpart, List<ExchangeLine> gave, List<ExchangeLine> got) {
        public Perspective {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(counterpart, "counterpart");
            gave = List.copyOf(gave);
            got = List.copyOf(got);
        }

        /** The other party's actor UUID, when it is an actor with a readable id. */
        public Optional<UUID> counterpartActor() {
            return counterpart.kind() == ExchangePartyKind.ACTOR ? uuid(counterpart.stableId()) : Optional.empty();
        }

        /** The other party's player UUID, when it is a player with a readable id. */
        public Optional<UUID> counterpartPlayer() {
            return counterpart.kind() == ExchangePartyKind.PLAYER ? uuid(counterpart.stableId()) : Optional.empty();
        }

        /**
         * The line as it is stored, opening with the other party as the one who acted. A player
         * counterpart is {@link ActorMemoryEntry#UNNAMED_PLAYER}, never a name: who that was is
         * said when the memory is read ({@link ActorMemoryEntry#naming}).
         *
         * @param residentName the other resident's name when the counterpart is one; unused for a
         *     player, and a resident nobody could name reads "Someone"
         */
        public String summary(Optional<String> residentName) {
            boolean player = counterpart.kind() == ExchangePartyKind.PLAYER;
            String unnamed = player ? ActorMemoryEntry.UNNAMED_PLAYER : "someone";
            String who = (player ? Optional.<String>empty() : residentName.filter(value -> !value.isBlank()))
                    .orElse(unnamed.substring(0, 1).toUpperCase(Locale.ROOT) + unnamed.substring(1));
            String line;
            if (got.isEmpty()) {
                line = who + " had " + items(gave) + " from me as a gift.";
            } else if (gave.isEmpty()) {
                line = who + " gave me " + items(got) + ".";
            } else {
                line = who + " traded me " + items(got) + " for my " + items(gave) + ".";
            }
            return line.length() <= ActorMemoryEntry.MAX_SUMMARY_CHARACTERS ? line : who + " traded with me.";
        }

        /** Creates the same durable player fact from either the physical history or the private owner receipt. */
        public PlayerDealRecord playerDeal(UUID operation, UUID character, Instant settledAt) {
            // A resident can physically exchange goods for a village. A plain market record
            // establishes what passed between the parties, without proving who owned the goods.
            String said = summary(Optional.empty()).replace(" for my ", " for ");
            return new PlayerDealRecord(operation, actorId, character,
                    counterpartPlayer().orElseThrow(), settledAt, dealItems(gave), dealItems(got), said);
        }

        private static List<PlayerDealRecord.Item> dealItems(List<ExchangeLine> lines) {
            return lines.stream().map(line -> new PlayerDealRecord.Item(line.item().value(), line.amount())).toList();
        }

        /** The deterministic memory source id for this party of one character at one time. */
        public UUID sourceId(UUID characterId, Instant occurredAt) {
            long window = Math.floorDiv(occurredAt.getEpochSecond(), WINDOW_SECONDS);
            String key = "epicai-minds/core-exchange/" + characterId + "/" + counterpart.kind() + "/"
                    + counterpart.stableId() + "/" + keys(gave) + "/" + keys(got) + "/" + window;
            return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The exchange an event reports as settled, or empty for any other event. */
    public static Optional<ExchangeRequestId> completedExchange(CoreEvent event) {
        Objects.requireNonNull(event, "event");
        boolean settled = event.kind() == CoreEventKind.EXCHANGE
                && event.detail().orElse(null) instanceof CoreEventDetail.RequestEnded ended
                && ended.family() == CoreEventDetail.RequestFamily.EXCHANGE && ended.completed();
        return settled ? event.stableReference().flatMap(ExchangeMemoryPolicy::uuid).map(ExchangeRequestId::new)
                : Optional.empty();
    }

    /**
     * Whether this stored memory is a settled exchange in which the character came by something:
     * one of the lines {@link Perspective#summary} writes, other than a present it gave away.
     */
    public static boolean pleasing(ActorMemoryEntry memory) {
        Objects.requireNonNull(memory, "memory");
        return memory.source().kind() == ActorMemorySource.Kind.OBSERVED_EVENT
                && CAME_BY.matcher(memory.summary()).matches();
    }

    /** Each actor party's view of a settled exchange; an exchange that moved nothing has none. */
    public static List<Perspective> perspectives(CompletedTradeRecord record) {
        Objects.requireNonNull(record, "record");
        List<Perspective> views = new ArrayList<>(2);
        if (record.firstToSecond().isEmpty() && record.secondToFirst().isEmpty()) {
            return views;
        }
        actor(record.first()).ifPresent(actor -> views.add(
                new Perspective(actor, record.second(), record.firstToSecond(), record.secondToFirst())));
        actor(record.second()).ifPresent(actor -> views.add(
                new Perspective(actor, record.first(), record.secondToFirst(), record.firstToSecond())));
        return views;
    }

    private static Optional<UUID> actor(ExchangeParty party) {
        return party.kind() == ExchangePartyKind.ACTOR ? uuid(party.stableId()) : Optional.empty();
    }

    private static Optional<UUID> uuid(String text) {
        try {
            return Optional.of(UUID.fromString(text));
        } catch (IllegalArgumentException notAUuid) {
            return Optional.empty();
        }
    }

    private static String items(List<ExchangeLine> lines) {
        String named = lines.stream().limit(MAX_ITEMS_NAMED)
                .map(line -> line.amount() + " " + plainWords(line.item().value()))
                .collect(Collectors.joining(", "));
        return lines.size() > MAX_ITEMS_NAMED ? named + " and other things" : named;
    }

    private static String keys(List<ExchangeLine> lines) {
        return lines.stream().map(line -> line.item().value()).distinct().sorted().collect(Collectors.joining(","));
    }

    private static String plainWords(String itemKey) {
        return itemKey.substring(itemKey.indexOf(':') + 1).replace('_', ' ');
    }
}
