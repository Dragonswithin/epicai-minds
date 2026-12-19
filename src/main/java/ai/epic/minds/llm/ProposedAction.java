package ai.epic.minds.llm;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * What a character's reply asks to do besides speak, exactly as the model named it.
 *
 * <p>This is the provider-neutral shape of the action fields a dialogue reply may carry when its
 * {@link LanguageModelRequest#actions()} flag offered them: an {@code action} word, and whichever
 * of a place, a target and item lines that action uses. It is words, not authority. The values are
 * bounded plain text the model wrote, such as {@code "go_to"} with the place {@code "home"}, or
 * {@code "give"} with {@code 2} of {@code "bread"}: nothing here says the action is offered, that the
 * place exists or that the items are carried. The dialogue runtime resolves a proposal against
 * what the game offers at that moment, and the owner of the character's behavior keeps the veto.
 * A reply whose action is {@code none} carries no proposal at all.
 *
 * @param action the action word, lowercase letters and underscores
 * @param place the place a {@code go_to} or {@code lead} names, or empty
 * @param target what a {@code fight} names, or empty
 * @param gives what the character hands over, at most {@link #MAX_LINES} lines
 * @param asks what the character asks for in return, at most {@link #MAX_LINES} lines
 */
public record ProposedAction(String action, String place, String target, List<Item> gives, List<Item> asks) {
    /** The action word of a reply that only speaks; such a reply carries no proposal. */
    public static final String NONE = "none";
    /** The action word that ends whatever the character is doing for the player. */
    public static final String STOP = "stop";
    /** Opens only the current giver's empty native window when its owner offered that action for this turn. */
    public static final String OPEN_GIFT = "open_gift";
    /**
     * Every action word a reply may use, in the order the reply format lists them. The list is fixed,
     * whatever a turn offers, so the provider compiles one reply grammar and reuses it.
     */
    public static final List<String> WORDS = List.of(NONE, "follow", "stay", "come_here", "go_to", "lead", "give",
            "take", "trade", "fight", "defend", "sell_from_store",
            "craft_to_order", "hire", "plant", "place_blocks", OPEN_GIFT, STOP);
    /** Most item lines on either side of a proposal. */
    public static final int MAX_LINES = 9;
    /** Longest place, target or item name, in UTF-16 code units. */
    public static final int MAX_NAME_CHARACTERS = 96;
    /** Largest count on one item line: a whole inventory of one item. */
    public static final int MAX_COUNT = 2_304;
    private static final Pattern ACTION = Pattern.compile("[a-z][a-z_]{0,31}");

    public ProposedAction {
        Objects.requireNonNull(action, "action");
        if (!ACTION.matcher(action).matches()) {
            throw new IllegalArgumentException("An action is a short lowercase word.");
        }
        place = name(place, "place", true);
        target = name(target, "target", true);
        gives = List.copyOf(Objects.requireNonNull(gives, "gives"));
        asks = List.copyOf(Objects.requireNonNull(asks, "asks"));
        if (gives.size() > MAX_LINES || asks.size() > MAX_LINES) {
            throw new IllegalArgumentException("A proposal names at most " + MAX_LINES + " item lines a side.");
        }
    }

    /** One item line: a plain item name and how many. */
    public record Item(String item, int count) {
        public Item {
            item = name(item, "item", false);
            if (count < 1 || count > MAX_COUNT) {
                throw new IllegalArgumentException("An item count is 1 to " + MAX_COUNT + ".");
            }
        }
    }

    private static String name(String value, String field, boolean mayBeEmpty) {
        Objects.requireNonNull(value, field);
        String name = value.strip();
        if (name.length() > MAX_NAME_CHARACTERS || (name.isEmpty() && !mayBeEmpty)
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("A proposal's " + field + " is one short plain-text name.");
        }
        return name;
    }
}
