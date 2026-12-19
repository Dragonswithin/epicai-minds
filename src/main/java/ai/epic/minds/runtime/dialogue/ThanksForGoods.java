package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps a resident from thanking a player for goods it never received. On Modded01 (2026-12-06)
 * Vance twice thanked the maintainer "for the bread" that the maintainer had only said he would give.
 *
 * <p>A thank-you that names a known item ("thanks for the bread") is kept only when the item was
 * received: delivered in this conversation by Villagers' own hand-over report
 * ({@link GiftRequestWords.Delivery}), or remembered as a gift from this player (the
 * {@code "<name> gave me <goods>."} lines that {@code Dealings.receivedFrom} supplies). Otherwise the
 * item is reworded as an offer ("thanks for your offer of bread"), which is true whether or not it
 * was ever handed over. Uncounted thanks for kindness, help or an offer are left alone. Pure: no
 * state, no I/O; English only.
 */
final class ThanksForGoods {
    private static final Pattern THANKS = Pattern.compile(
            "\\b(?:thanks?|thank you)(?: again| so much| kindly| very much)? for ((?:the|your|those|that|these|all the|all that) [^.!?;]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PART = Pattern.compile(
            "(the|your|those|that|these|all the|all that) ((?:[0-9]+ )?[a-z][a-z ]{0,30}?)(?=,| and |$)", Pattern.CASE_INSENSITIVE);

    private ThanksForGoods() { }

    /**
     * {@code reply} with every thanked-for item that was not received reworded as an offer.
     *
     * @param remembered this player's remembered gifts to the resident, as memory lines
     * @param delivered goods Villagers reported handed over in this conversation
     */
    static String checked(String reply, List<String> remembered, List<ResidentActionPort.Stack> delivered,
                          Predicate<String> isItem) {
        Matcher thanks = THANKS.matcher(reply);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (thanks.find()) {
            String phrase = thanks.group(1);
            Matcher part = PART.matcher(phrase);
            StringBuilder fixed = new StringBuilder();
            int at = 0;
            while (part.find()) {
                String noun = part.group(2).strip().toLowerCase(Locale.ROOT).replaceFirst("^[0-9]+ ", "");
                var item = SpokenTradeStock.item(noun, isItem);
                fixed.append(phrase, at, part.start());
                if (item.isPresent() && !received(item.orElseThrow(), noun, remembered, delivered)) {
                    fixed.append("your offer of ").append(part.group(2).strip());
                } else {
                    fixed.append(part.group());
                }
                at = part.end();
            }
            fixed.append(phrase.substring(at));
            out.append(reply, last, thanks.start(1)).append(fixed);
            last = thanks.end(1);
        }
        return out.append(reply.substring(last)).toString();
    }

    private static boolean received(String itemKey, String noun, List<String> remembered,
                                    List<ResidentActionPort.Stack> delivered) {
        if (delivered.stream().anyMatch(stack -> stack.itemKey().equals(itemKey))) {
            return true;
        }
        String words = itemKey.substring(itemKey.indexOf(':') + 1).replace('_', ' ');
        return remembered.stream().map(line -> line.toLowerCase(Locale.ROOT))
                .anyMatch(line -> line.contains(words) || line.contains(noun));
    }
}
