package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PlayerDealRecord;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Decides in code whether a promise of goods that a conversation memory reports kept is backed by a
 * completed hand-over (asked whether a promise of goods should count as kept only
 * against a real hand-over receipt: "Yes, require a receipt").
 *
 * <p>{@link ConversationMemoryWriter} asks it after the memory request answers. A promise names goods
 * when an item of the server's registry, or the last word of one ("logs" for any log), follows a
 * hand-over verb such as bring, fetch, give or trade within a few words, or follows a count ("30
 * acacia logs"). A promise that names none, such as one to meet at the bell, is settled on the
 * recollection's word as before. One that names goods is backed only by a completed exchange or
 * accepted gift between the same character and player, read back as a {@link PlayerDealRecord#TOPIC}
 * memory ({@link PlayerDealRecord#asMemory}), that happened at or after the promise and moved any of
 * the goods it names, in either direction: a receipt says what moved, not who owed it. A promise
 * reported dropped needs no receipt. A promise that loses its settlement here simply stays open until
 * a later talk settles it or it lapses.
 *
 * <p>Pure and stateless; the registry names are the writer's snapshot, taken on the server thread.
 */
final class PromiseEvidence {
    /** Words that make what follows them something to be handed over. */
    private static final Set<String> HANDOVER_VERBS = Set.of("bring", "brings", "brought", "bringing", "give", "gives",
            "gave", "giving", "fetch", "fetches", "fetched", "fetching", "deliver", "delivers", "delivered", "hand",
            "hands", "handed", "pay", "pays", "paid", "trade", "trades", "traded", "sell", "sells", "sold", "buy", "buys",
            "bought", "lend", "lends", "lent", "share", "shared", "spare", "spared", "send", "sent", "owe", "owes",
            "owed");
    /** Most words between a hand-over verb and the goods it hands over: "fetch me a stack of acacia logs". */
    static final int VERB_REACH = 6;
    /** Most words in one item name. */
    private static final int MAX_ITEM_WORDS = 4;
    private static final Pattern WORD = Pattern.compile("[a-z0-9']+");

    private PromiseEvidence() {
    }

    /**
     * The goods a promise names: registry item names and the last words of item names, singular,
     * in lower case; empty when it names none.
     */
    static Set<String> goodsNamed(String promise, Set<String> itemNames) {
        Objects.requireNonNull(promise, "promise");
        Set<String> nouns = nouns(itemNames);
        List<String> words = WORD.matcher(promise.toLowerCase(Locale.ROOT)).results()
                .map(java.util.regex.MatchResult::group).toList();
        Set<String> named = new HashSet<>();
        int lastVerb = -VERB_REACH - 1; // No verb yet; never Integer.MIN_VALUE, whose difference overflows.
        for (int start = 0; start < words.size(); start++) {
            if (HANDOVER_VERBS.contains(words.get(start))) {
                lastVerb = start;
                continue;
            }
            boolean counted = start > 0 && (words.get(start - 1).matches("[0-9]+") || isCountWord(words.get(start - 1)));
            if (start - lastVerb > VERB_REACH && !counted) {
                continue;
            }
            for (int length = Math.min(MAX_ITEM_WORDS, words.size() - start); length >= 1; length--) {
                String phrase = singular(String.join(" ", words.subList(start, start + length)));
                if (itemNames.contains(phrase) || length == 1 && nouns.contains(phrase)) {
                    named.add(phrase);
                    start += length - 1; // "acacia logs" is one good, not that and "logs" again.
                    break;
                }
            }
        }
        return Set.copyOf(named);
    }

    /**
     * Whether a promise reported kept may be closed as kept.
     *
     * @param promise the open promise, as the character holds it
     * @param receipts the character's memories with the player; only completed hand-overs count
     * @param itemNames the registry's item names, lower case with spaces
     */
    static boolean backed(ActorMemoryEntry promise, List<ActorMemoryEntry> receipts, UUID player, Set<String> itemNames) {
        Set<String> goods = goodsNamed(promise.summary(), itemNames);
        if (goods.isEmpty()) {
            return true;
        }
        Instant since = promise.source().occurredAt();
        for (ActorMemoryEntry receipt : receipts) {
            if (!receipt.topic().filter(PlayerDealRecord.TOPIC::equals).isPresent()
                    || !receipt.counterpart().filter(player::equals).isPresent()
                    || receipt.source().occurredAt().isBefore(since)) {
                continue;
            }
            List<String> moved = WORD.matcher(receipt.summary().toLowerCase(Locale.ROOT)).results()
                    .map(java.util.regex.MatchResult::group).map(PromiseEvidence::singular).toList();
            String line = " " + String.join(" ", moved) + " ";
            if (goods.stream().anyMatch(good -> line.contains(" " + good + " "))) {
                return true;
            }
        }
        return false;
    }

    /** The last word of every item name of more than one word: "log" of "acacia log". */
    private static Set<String> nouns(Set<String> itemNames) {
        Set<String> nouns = new HashSet<>();
        for (String name : itemNames) {
            int space = name.lastIndexOf(' ');
            if (space > 0) {
                nouns.add(singular(name.substring(space + 1)));
            }
        }
        return nouns;
    }

    private static boolean isCountWord(String word) {
        return Set.of("two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
                "dozen", "stack", "few", "several").contains(word);
    }

    /** "logs" as "log", "loaves" as "bread", "planks" kept as the registry spells it. */
    private static String singular(String phrase) {
        if (phrase.endsWith("loaves") || phrase.endsWith("loaf")) {
            return "bread";
        }
        if (phrase.endsWith("planks") || phrase.endsWith("stairs") || phrase.endsWith("glass") || phrase.endsWith("grass")) {
            return phrase;
        }
        if (phrase.endsWith("ies") && phrase.length() > 4) {
            return phrase.substring(0, phrase.length() - 3) + "y";
        }
        if (phrase.endsWith("es") && (phrase.endsWith("ches") || phrase.endsWith("shes") || phrase.endsWith("xes"))) {
            return phrase.substring(0, phrase.length() - 2);
        }
        return phrase.endsWith("s") && !phrase.endsWith("ss") ? phrase.substring(0, phrase.length() - 1) : phrase;
    }
}
