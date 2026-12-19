package ai.epic.minds.memory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Itemized facts from one completed physical exchange, never an offer, debt or price authority.
 * Character/player ownership survives prose pruning; the exact transaction identifies retries.
 * The ingestion owner admits Core's settled exchanges and Villagers' accepted gift-close receipts
 * with their original actors, characters, givers and physical operation IDs. A Villagers Store
 * receipt may identify the source of goods in the same original physical sale. This provenance
 * refines the wording of the existing fact without changing its itemization or transaction ID.
 * The accepted gift feed likewise identifies whether the giver used a window or an agreed drop.
 * Older and unqualified records retain their original wording.
 */
public record PlayerDealRecord(UUID transactionId, UUID actorId, UUID memoryIdentity,
                               UUID playerId, Instant completedAt, List<Item> gave, List<Item> got, String summary,
                               boolean confirmedVillageStore, GiftHandover giftHandover) {
    /** Physical source reported by the gift owner. Other completed deals have no gift-source evidence. */
    public enum GiftHandover {
        UNSPECIFIED(""), WINDOW_CLOSE(" I received the gift through the gift window."),
        AGREED_GROUND_PICKUP(" I picked the gift up from the ground.");

        private final String detail;
        GiftHandover(String detail) { this.detail = detail; }
    }

    /** An ordinary completed exchange with optional confirmed Store ownership. */
    public PlayerDealRecord(UUID transactionId, UUID actorId, UUID memoryIdentity, UUID playerId, Instant completedAt,
                            List<Item> gave, List<Item> got, String summary, boolean confirmedVillageStore) {
        this(transactionId, actorId, memoryIdentity, playerId, completedAt, gave, got, summary,
                confirmedVillageStore, GiftHandover.UNSPECIFIED);
    }

    /** A physical exchange without separate proof of village Store ownership. */
    public PlayerDealRecord(UUID transactionId, UUID actorId, UUID memoryIdentity, UUID playerId, Instant completedAt,
                            List<Item> gave, List<Item> got, String summary) {
        this(transactionId, actorId, memoryIdentity, playerId, completedAt, gave, got, summary, false);
    }

    public static final int MAX_LINES = 128;
    public static final String TOPIC = "trade";

    public record Item(String key, int amount) {
        public Item {
            Objects.requireNonNull(key, "key");
            if (!key.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || key.length() > 128 || amount <= 0) {
                throw new IllegalArgumentException("Invalid completed-deal item.");
            }
        }
    }

    public PlayerDealRecord {
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(completedAt, "completedAt");
        gave = canonical(gave);
        got = canonical(got);
        if (gave.isEmpty() && got.isEmpty()) {
            throw new IllegalArgumentException("A completed deal must move something.");
        }
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(giftHandover, "giftHandover");
        if (giftHandover != GiftHandover.UNSPECIFIED && (!gave.isEmpty() || got.isEmpty() || confirmedVillageStore
                || !summary.equals(giftSummary(got, giftHandover)))) {
            throw new IllegalArgumentException("A gift handover must describe exactly the accepted gift.");
        }
        // Reuse the same text/attribution validation as every observed memory.
        new ActorMemoryEntry(actorId, memoryIdentity,
                new ActorMemorySource(transactionId, ActorMemorySource.Kind.OBSERVED_EVENT, completedAt),
                summary, completedAt, Optional.of(playerId), Optional.of(TOPIC), false, java.util.Optional.empty());
    }

    private static List<Item> canonical(List<Item> source) {
        Objects.requireNonNull(source, "items");
        if (source.size() > MAX_LINES) {
            throw new IllegalArgumentException("Completed deal has too many item lines.");
        }
        Map<String, Integer> totals = new TreeMap<>();
        for (Item item : source) {
            Objects.requireNonNull(item, "item");
            totals.merge(item.key(), item.amount(), Math::addExact);
        }
        return totals.entrySet().stream().map(entry -> new Item(entry.getKey(), entry.getValue())).toList();
    }

    /**
     * Projects what a resident actually received through a completed gift window or an agreed ground pickup.
     * The owner supplies the original operation and settlement time. Unaccepted items and returned property
     * leave no gift memory.
     */
    public static Optional<PlayerDealRecord> receivedGift(UUID operation, UUID actor, UUID character, UUID giver,
                                                          Instant acceptedAt, List<Item> accepted) {
        return receivedGift(operation, actor, character, giver, acceptedAt, accepted, GiftHandover.UNSPECIFIED);
    }

    /** Same original gift facts, with the handover verified by the owner's receipt. */
    public static Optional<PlayerDealRecord> receivedGift(UUID operation, UUID actor, UUID character, UUID giver,
                                                          Instant acceptedAt, List<Item> accepted, GiftHandover handover) {
        List<Item> received = canonical(accepted);
        if (received.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new PlayerDealRecord(operation, actor, character, giver, acceptedAt,
                List.of(), received, giftSummary(received, handover), false, handover));
    }

    static String giftSummary(List<Item> received, GiftHandover handover) {
        String items = received.stream().limit(3).map(item -> item.amount() + " "
                + item.key().substring(item.key().indexOf(':') + 1).replace('_', ' '))
                .collect(java.util.stream.Collectors.joining(", "));
        String summary = "A player gave me " + items + (received.size() > 3 ? " and other things." : ".");
        if (summary.length() + handover.detail.length() > ActorMemoryEntry.MAX_SUMMARY_CHARACTERS) {
            summary = "A player gave me a gift.";
        }
        return summary + handover.detail;
    }

    /** Applied only for a settled, owner-confirmed Store receipt. Payment belongs to the village. */
    public PlayerDealRecord fromVillageStore() {
        if (gave.size() != 1 || got.isEmpty()) {
            throw new IllegalArgumentException("A native Store sale has one result and actual payment.");
        }
        return new PlayerDealRecord(transactionId, actorId, memoryIdentity, playerId, completedAt, gave, got,
                sharedTrade(gave, got), true);
    }

    private static String sharedTrade(List<Item> goods, List<Item> payment) {
        String line = "A player traded " + describe(payment) + " for " + describe(goods) + " from the village's supplies" + ".";
        return line.length() > ActorMemoryEntry.MAX_SUMMARY_CHARACTERS ? "A player traded for goods from the village's supplies." : line;
    }

    private static String describe(List<Item> lines) {
        return lines.stream().map(item -> item.amount() + " "
                + item.key().substring(item.key().indexOf(':') + 1).replace('_', ' '))
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** Routed through ordinary central memory recall, never directly into a prompt. */
    public ActorMemoryEntry asMemory() {
        UUID source = UUID.nameUUIDFromBytes(("epicai-minds/completed-deal/" + memoryIdentity + "/" + transactionId)
                .getBytes(StandardCharsets.UTF_8));
        return tradeWording(new ActorMemoryEntry(actorId, memoryIdentity,
                new ActorMemorySource(source, ActorMemorySource.Kind.OBSERVED_EVENT, completedAt), summary,
                completedAt, Optional.of(playerId), Optional.of(TOPIC), false, java.util.Optional.empty()));
    }

    // Only the exact grammar of historical, code-authored physical exchanges is projected differently.
    private static final String ITEMS = "[0-9]+ [a-z0-9 ./_-]+(?:, [0-9]+ [a-z0-9 ./_-]+)*";
    private static final java.util.regex.Pattern BOUGHT = java.util.regex.Pattern.compile(
            "A player bought (" + ITEMS + ") (from me|at the village store) for (" + ITEMS + ")\\.");
    private static final java.util.regex.Pattern SOLD = java.util.regex.Pattern.compile(
            "A player sold me (" + ITEMS + ") for (" + ITEMS + ")\\.");

    public static ActorMemoryEntry tradeWording(ActorMemoryEntry memory) {
        if (memory.source().kind() != ActorMemorySource.Kind.OBSERVED_EVENT || memory.topic().filter(TOPIC::equals).isEmpty()) {
            return memory;
        }
        String old = memory.summary();
        if (old.equals("A player made a purchase at the village store.")) {
            return memory.reading("A player traded for goods from the village's supplies.");
        }
        var bought = BOUGHT.matcher(old);
        var sold = SOLD.matcher(old);
        String words;
        if (bought.matches()) {
            words = bought.group(2).equals("from me")
                    ? "A player traded me " + bought.group(3) + " for " + bought.group(1) + "."
                    : "A player traded " + bought.group(3) + " for " + bought.group(1) + " from the village's supplies.";
        } else if (sold.matches()) {
            words = "A player traded me " + sold.group(1) + " for " + sold.group(2) + ".";
        } else {
            return memory;
        }
        return memory.reading(words.length() <= ActorMemoryEntry.MAX_SUMMARY_CHARACTERS ? words : "A player traded with me.");
    }
}
