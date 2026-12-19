package ai.epic.minds.runtime.dialogue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Has a resident show a line over its head, with no Villagers type in it.
 *
 * <p>what a resident says is to show over its head as well as in chat, whether
 * it is talking with another resident or answering a player. The label over a resident belongs
 * to whoever owns its body, so Minds only asks: the adapter over the Villagers API registers this
 * as a Bukkit service where that API offers speech, and Villagers shows the line and puts its
 * usual label back afterwards. Without it a line is shown in chat alone. Called on the server
 * thread.
 */
public interface ResidentSpeechPort {
    /**
     * Asks that a resident show a line over its head for a while.
     *
     * @param actorId the speaking resident's Core actor
     * @param text what it says, already short enough for {@link #maxCharacters}
     * @param ticks how long the line should show, in server ticks
     * @param audience the players who may see it
     * @return true when the line was put up
     */
    boolean say(UUID actorId, String text, int ticks, List<UUID> audience);

    /** The longest line the owner of the label shows whole, in characters. */
    int maxCharacters();

    /**
     * A longer text as the few lines it is shown in, one after another: each cut at a word to what
     * shows whole over a head, and the last ending in an ellipsis when the text runs on past
     * {@code maxPages}.
     *
     * @return at most {@code maxPages} lines, none empty; a text that fits is its own single line
     */
    static List<String> pages(String text, int maxCharacters, int maxPages) {
        List<String> pages = new ArrayList<>();
        String rest = text.strip();
        while (!rest.isEmpty() && pages.size() < maxPages) {
            if (rest.length() <= maxCharacters || pages.size() == maxPages - 1) {
                String last = shortened(rest, maxCharacters);
                if (!last.isEmpty()) {
                    pages.add(last);
                }
                break;
            }
            int cut = rest.lastIndexOf(' ', maxCharacters);
            if (cut < maxCharacters / 2) {
                cut = maxCharacters; // A word too long to cut at is cut where it must be.
            }
            pages.add(rest.substring(0, cut).stripTrailing());
            rest = rest.substring(cut).stripLeading();
        }
        return List.copyOf(pages);
    }

    /**
     * A line cut at a word to what shows whole over a head, with an ellipsis when it was cut.
     *
     * @return the text itself when it fits; empty when nothing of it can be shown
     */
    static String shortened(String text, int maxCharacters) {
        if (text.length() <= maxCharacters || maxCharacters < 2) {
            return text.length() <= maxCharacters ? text : "";
        }
        String cut = text.substring(0, maxCharacters - 1);
        int space = cut.lastIndexOf(' ');
        return (space > maxCharacters / 2 ? cut.substring(0, space) : cut).stripTrailing() + "…";
    }
}
