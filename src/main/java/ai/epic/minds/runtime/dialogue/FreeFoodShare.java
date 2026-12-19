package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Recognizes one named food offered privately and the share the resident agrees to take.
 * A direct question asking whether the resident wants the offered food carries the same terms.
 * A reply to a quantity question can narrow them on that player's next turn. The public food
 * registry confirms the key. Only {@link ConversationApprovals} obtains the actual owner offer.
 * A discussion supplies proposed terms only. Villagers verifies possession, eligibility and actual transfers.
 */
final class FreeFoodShare {
    private static final String NUMBER = "(?:" + StatedPrices.NUMBER + ")";
    private static final Pattern OFFER = Pattern.compile("\\bi have (" + NUMBER + ") ([a-z]+(?: [a-z]+){0,3}) "
            + "(?:you can have|to share|to give you(?: as a gift)?|for you as a gift)[.!]?"
            + "(?: please ask me for (" + NUMBER + ") as a gift[.!]?| would you like (?:it|them|that)\\?)?$");
    // These standalone pleasantries may precede a first-person offer; a quoted, third-party,
    // hypothetical or conditional prefix cannot become the player's willingness.
    private static final Pattern INTRO = Pattern.compile("(?:(?:hey|hi|hello|good (?:morning|afternoon|evening))(?: [a-z][a-z_'’-]{0,23})?"
            + "|(?:good|nice|pleased) to meet you|my name is [a-z][a-z_'’-]{0,23}|(?:and )?yes)");
    private static final Pattern NEGOTIATE = Pattern.compile("\\b(?:how (?:much|many)|what (?:amount|quantity)|"
            + "(?:could|would|will) you spare|how many (?:can|could))\\b");
    private static final Pattern FOLLOWUP_COUNT = Pattern.compile("(?:^|[,;.!?]\\s*|\\band )(?:(?:yes|sure|okay)[, ]+)?"
            + "(" + NUMBER + ") ([a-z]+(?: [a-z]+){0,3}?)"
            + "(?:[, ]+(?:sure|yes|okay|is fine|you can have))?[.!]?$");
    private static final Pattern TRAVEL_QUESTION = Pattern.compile("(?<=[.?!])\\s+(?:are you (?:settling in|staying|visiting|"
            + "passing through)|where are you (?:from|headed))[^.?!]{0,70}\\?$");
    private static final Pattern WILLING = Pattern.compile("\\b(?:i(?:'ll| will|'d| would| could) (?:gladly |happily )?"
            + "(?:take|accept|like|use)|i(?:'d| would) (?:be (?:glad|happy) to take|love)|could i have|may i have|could i ask (?:you )?for|could i trouble you for|would you be willing to part with)\\s+"
            + "(?:just |only )?");
    private static final Pattern COUNTED = Pattern.compile("\\b(" + NUMBER + ")\\s+");
    // Allow only a complete unconditional disclaimer. The rest of the utterance still faces every terms check.
    private static final Pattern NO_PAYMENT = Pattern.compile(
            "(?:^|(?<=[.!?])\\s+)i have no emeralds to pay you back with(?:,? though)?[.!](?=\\s|$)");
    private static final Pattern MIXED_CURRENCY = Pattern.compile("\\b(?:emeralds?|diamonds?|coins?|gold)\\b");
    private static final Pattern DISQUALIFIES = Pattern.compile("\\b(?:no|not|never|cannot|can't|won't|don't|rather|"
            + "wouldn't|couldn't|instead|unless|or|pass|decline|prefer|owe|owed|payment|paid|pay|trade|trading|"
            + "sell|sold|buy|buying|barter|exchange|price|repay|debt|credit|wages?|in return|make it up to you|"
            + "someone|says?|said|suppose|pretend|hypothetical|wish|might|maybe|perhaps|keep (?:it|them|your))\\b"
            + "|\\bif (?!you(?:'re| are) willing\\b)|\\bfor (?:a |an |one |two |three |\\d)");

    /** Only an affirmative statement of a different bill, a refusal, or counterterms contradict a fully bound TAKE. */
    private static final Pattern REFUSAL = Pattern.compile("\\b(?:no thanks|no,? thank you|i (?:decline|refuse|pass)|"
            + "i(?:'ll| will) pass|i (?:do not|don't|cannot|can't|will not|won't) (?:want|accept|take|use|need)(?! (?:all|the whole|the full))|"
            + "i(?:'d| would) rather not|keep (?:it|them|your|the bread)|i (?:already )?have enough)\\b");
    private static final Pattern COUNTERPAYMENT = Pattern.compile("\\b(?:in exchange|on credit|as (?:payment|a loan)|"
            + "(?:will|'ll|can|must|shall|should|would|could) (?:pay|repay|owe|sell|buy|trade)|"
            + "(?:pay|repay) (?:you|me|later)|make it up to you|in return for|you owe|i owe|"
            + "instead|unless|my price|as a debt)\\b|\\bif (?!you(?:'re| are) willing\\b)"
            + "|\\bfor (?:" + NUMBER + ") (?:emeralds?|diamonds?|coins?)\\b");
    private static final Pattern MEASURED_REQUEST = Pattern.compile("^([a-z ]{1,38}?) (?:would be (?:plenty|enough|"
            + "lovely|welcome)|will do)\\b");

    /** One canonical registry food, a total offered, and any exact smaller share explicitly requested by the player. */
    record Offer(String item, String key, int total, Integer share) {
        String noun() {
            return GiftRequestWords.noun(item) + "\\b";
        }

        /** An empty structured TAKE needs a genuine present assent to the player's one exact share. */
        Optional<ProposedAction> assentToExactShare(String reply) {
            if (share == null || !opposingTerms(reply).isEmpty()) { return Optional.empty(); }
            String words = normalized(reply);
            if (!words.matches("(?:yes,? please|yes,? gladly|i(?:'ll| will) (?:gladly )?(?:take|accept) "
                    + "(?:it|them|that share)|i(?:'d| would) be (?:glad|happy) (?:of|to accept) (?:it|them|that share))[.!]?")) {
                return Optional.empty();
            }
            return Optional.of(new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item(key, share))));
        }

        /** The original typed action already expresses willingness; only its actual opposing terms veto it. */
        String opposingTerms(String reply) {
            String said = NO_PAYMENT.matcher(termsText(reply)).replaceAll(" ").strip();
            if (REFUSAL.matcher(said).find()) { return "resident_declined"; }
            if (COUNTERPAYMENT.matcher(said).find()) { return "counterpayment"; }
            var named = Pattern.compile("^" + noun());
            var requests = WILLING.matcher(said);
            while (requests.find()) {
                var count = COUNTED.matcher(said.substring(requests.end()));
                if (!count.lookingAt()) { continue; }
                String after = said.substring(requests.end() + count.end());
                if (StatedPrices.number(count.group(1)) != share
                        || !(named.matcher(after).find() || after.startsWith("of them") || after.startsWith("of those"))) {
                    return "spoken_terms_conflict";
                }
            }
            var counts = COUNTED.matcher(said);
            while (counts.find()) {
                String after = said.substring(counts.end());
                var request = MEASURED_REQUEST.matcher(after);
                if (request.find() && !COUNTED.matcher(request.group(1) + " ").find()
                        && (StatedPrices.number(counts.group(1)) != share || !request.group(1).matches(noun()))) { return "spoken_terms_conflict"; }
            }
            return "";
        }
    }

    private FreeFoodShare() { }

    static boolean unsuitable(String words) {
        String line = NO_PAYMENT.matcher(termsText(words)).replaceAll(" ").strip();
        return DISQUALIFIES.matcher(line).find() || line.contains("\"");
    }

    /** Binds only an explicit current-turn offer of a single registry food. */
    static Optional<Offer> offered(String input, Predicate<String> registryFood) {
        String line = normalized(input);
        var offer = OFFER.matcher(line);
        if (!offer.find()) { return Optional.empty(); }
        String intro = line.substring(0, offer.start()).strip();
        if (!intro.isEmpty()) {
            for (String part : intro.split("[.!?,]+")) {
                if (!part.isBlank() && !INTRO.matcher(part.strip()).matches()) { return Optional.empty(); }
            }
        }
        String item = offer.group(2);
        if (item.matches("loaf|loaves|(?:loaf|loaves) of bread")) { item = "bread"; }
        String key = "minecraft:" + item.replace(' ', '_');
        if (!registryFood.test(key)) { return Optional.empty(); }

        int offered = StatedPrices.number(offer.group(1));
        Integer requested = offer.group(3) == null ? null : StatedPrices.number(offer.group(3));
        if (offered < 1 || offered > 64 || requested != null && (requested < 1 || requested > offered)) {
            return Optional.empty();
        }
        // A single offered unit has only one possible positive share. Larger offers still
        // allow the resident to name a smaller share unless the player specified one.
        if (requested == null && offered == 1) { requested = 1; }
        return Optional.of(new Offer(item, key, offered, requested));
    }

    /** Reconstructs omitted pending terms only from a matching willing reply. */
    static Optional<ProposedAction> proposed(Offer offer, String reply) {
        String line = NO_PAYMENT.matcher(termsText(reply)).replaceAll(" ").strip();
        if (unsuitable(line) || MIXED_CURRENCY.matcher(line).find()) { return Optional.empty(); }
        String noun = offer.noun();
        Integer requested = offer.share();
        var willing = WILLING.matcher(line);
        boolean wants = willing.find();
        var askedNoun = Pattern.compile("^" + noun);
        var plenty = Pattern.compile("^" + noun + "\\s+(?:would be (?:plenty|enough|lovely|welcome)|will do)\\b");
        Integer share = null;
        for (var count = COUNTED.matcher(line); count.find();) {
            String tail = line.substring(count.end());
            boolean article = count.group(1).equals("a") || count.group(1).equals("an");
            boolean namesFood = askedNoun.matcher(tail).find();
            if (article && !namesFood) { continue; }
            var continuation = askedNoun.matcher(tail);
            if (continuation.find() && tail.substring(continuation.end()).matches(
                    "(?: of bread)? and (?!call it a fair start[.!]|that(?:'s| is) enough[.!]).*")) {
                return Optional.empty();
            }
            if (share != null || !namesFood || !(wants && willing.end() == count.start() || plenty.matcher(tail).find())) {
                return Optional.empty();
            }
            share = StatedPrices.number(count.group(1));
        }
        if (share == null && requested != null && wants && line.substring(willing.end()).matches("(?:them|that share|those)(?:[.!?,].*)?")) {
            share = requested;
        }
        if (share == null || share < 1 || share > offer.total() || requested != null && !requested.equals(share)) {
            return Optional.empty();
        }
        return Optional.of(new ProposedAction("take", "", "", List.of(), List.of(new ProposedAction.Item(offer.key(), share))));
    }

    /** Only the immediately preceding private quantity question can supply a missing offer here. */
    static Optional<Offer> clarified(Offer previous, String reply) {
        if (previous == null) { return Optional.empty(); }
        String words = normalized(reply);
        if (unsuitable(words) || MIXED_CURRENCY.matcher(words).find()) { return Optional.empty(); }
        var count = FOLLOWUP_COUNT.matcher(words);
        if (!count.find() || !count.group(2).matches(previous.noun())) { return Optional.empty(); }
        // If other quantities or an earlier handover were also mentioned, let the owner ask again.
        if (COUNTED.matcher(words.substring(0,count.start())).find()) { return Optional.empty(); }
        int agreed = StatedPrices.number(count.group(1));
        if (agreed < 1 || agreed > previous.total() || previous.share() != null && agreed != previous.share()) {
            return Optional.empty();
        }
        return Optional.of(new Offer(previous.item(),previous.key(),previous.total(),agreed));
    }

    static boolean asksQuantity(String words) {
        return words.contains("?") && NEGOTIATE.matcher(normalized(words)).find() && !unsuitable(words);
    }

    private static String termsText(String words) {
        String line = normalized(words);
        var travel = TRAVEL_QUESTION.matcher(line);
        // Keep a combined goods/price/delivery question in the comparison even if it mentions travel.
        if (travel.find() && !COUNTED.matcher(travel.group()).find() && !MIXED_CURRENCY.matcher(travel.group()).find()
                && !travel.group().matches(".*\\b(?:take|give|pay|trade|offer|owe|instead|unless|gift|bread|items?)\\b.*")) {
            return line.substring(0,travel.start());
        }
        return line;
    }

    private static String normalized(String line) {
        return line.strip().toLowerCase(Locale.ROOT).replace('’', '\'');
    }
}
