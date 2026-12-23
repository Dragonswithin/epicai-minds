package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Builds the one request that asks a model to name a village, and judges whether the name that
 * came back may be kept.
 *
 * <p>The request gives the model the plain facts the village's owner holds of it
 * ({@link VillageNamePort.Facts}): the kind of country, how high it stands, how many live there
 * and by what trades, what it has, its nearest neighbour and the names other villages already
 * carry. It holds no key, coordinate, resident or player: a name is made from the place alone.
 *
 * <p>The provider's codec has already made sure the reply is one bounded plain line.
 * {@link #accepted} is the judgement in code that decides whether it is a name: letters only,
 * with single spaces, hyphens or apostrophes inside it, {@value #MIN_CHARACTERS} to
 * {@link LanguageModelRequest#MAX_NAME_CHARACTERS} characters in at most {@value #MAX_WORDS} words,
 * beginning with a capital, not a bare word for a settlement, not the name of the game, nothing
 * {@link ReplyGuard} refuses, and not a name another village has. A name is kept for good and
 * said by every resident of the village, so one that fails any of these is thrown away and asked
 * for again later, never mended. A name somebody typed passes the same judgement
 * ({@link VillageRenaming}), and {@link #RULE} says it in words. Pure: no state, no I/O.
 */
public final class VillageNamePrompt {
    /** Visible-output budget asked for a name, in tokens. */
    static final int OUTPUT_TOKENS = 64;
    /** The fewest characters a name has. */
    static final int MIN_CHARACTERS = 3;
    /** The most words a name has. */
    static final int MAX_WORDS = 3;
    /** What {@link #accepted} asks of a name, in words for somebody who typed one that it refused. */
    public static final String RULE = "letters only, with single spaces, hyphens or apostrophes, a capital to begin it, at "
            + "most three words and 32 characters, and unlike every other village's";
    /** The rest of a word after its first run of letters: further runs joined by a hyphen or an apostrophe. */
    private static final String JOINED = "(?:['-][A-Za-z]+)*";
    private static final Pattern NAME = Pattern.compile(
            "[A-Z][A-Za-z]*" + JOINED + "(?: [A-Za-z]+" + JOINED + "){0," + (MAX_WORDS - 1) + "}");
    /** Whole replies that are a word for a place and no name of one. */
    private static final Set<String> NO_NAME = Set.of("village", "the village", "town", "the town", "hamlet",
            "the hamlet", "settlement", "the settlement", "unnamed", "nameless", "unknown", "none", "name");
    private static final String TASK = """
            You name one village in a Minecraft world. Its own people will call it by this name from now on, \
            and so will travellers and the folk of other villages. Give it the kind of name a real village \
            carries: plain, old-sounding, and taken from the land it stands in or from what its people live by.
            """;
    private static final String RULES = """
            How to name it:
            - One name of one to three words, written as a place name is, with a capital letter to begin it. \
            Letters only, with a space, a hyphen or an apostrophe where the name needs one: no digits and no \
            other marks.
            - Most villages carry a single word, two plain parts grown together over the years. Use two or \
            three words only where one will not do.
            - Make it from what "context" tells you: the kind of country, how high it stands above the sea, \
            what its people work at and what the village has. Take one of those things, two at most; a name \
            is not a list of what is there. A village among pines is not named for sand, nor a village of \
            farmers for a mine it does not have.
            - Ordinary, as villages are: nothing grand, magical, royal or modern, no joke, and nothing from \
            any other world, book or game.
            - Never one of "names_already_taken", and nothing that could be mistaken for one of them.
            - Not a person's name alone, and not just a word for a settlement, such as "Village".
            """;

    private VillageNamePrompt() {
    }

    /**
     * The request that names this village.
     *
     * @param actorId the resident whose conversation occasioned the naming, to whom it is charged
     */
    public static LanguageModelRequest request(UUID actorId, VillageNamePort.Facts village) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(village, "village");
        JsonObject context = new JsonObject();
        if (!village.biomeKey().isBlank()) {
            context.addProperty("kind_of_country", ObservedBodyContext.words(village.biomeKey()));
        }
        context.addProperty("blocks_above_the_sea", village.blocksAboveSea());
        context.addProperty("people", village.residents());
        if (!village.trades().isEmpty()) {
            JsonObject trades = new JsonObject();
            village.trades().forEach((trade, count) -> trades.addProperty(ObservedBodyContext.words(trade), count));
            context.add("their_trades", trades);
        }
        village.houses().ifPresent(houses -> context.addProperty("houses", houses));
        JsonArray has = new JsonArray();
        if (village.fields()) {
            has.add("fields");
        }
        if (village.quarry()) {
            has.add("a quarry");
        }
        if (village.wall()) {
            has.add("a wall, built or being built");
        }
        if (village.meetingWell()) {
            has.add("a meeting well with a bell");
        }
        if (!has.isEmpty()) {
            context.add("it_has", has);
        }
        village.nearest().ifPresent(neighbour -> {
            JsonObject other = new JsonObject();
            neighbour.name().ifPresent(name -> other.addProperty("name", name));
            other.addProperty("paces_away", neighbour.paces());
            other.addProperty("toward", "the " + neighbour.direction());
            context.add("nearest_other_village", other);
        });
        if (!village.namesTaken().isEmpty()) {
            JsonArray taken = new JsonArray();
            village.namesTaken().forEach(taken::add);
            context.add("names_already_taken", taken);
        }
        return new LanguageModelRequest(actorId, UUID.randomUUID(), LanguageModelRequest.Intent.VILLAGE_NAME,
                TASK + "\n" + RULES, context.toString(), "Name this village.", OUTPUT_TOKENS);
    }

    /**
     * Reads a completed request's text as a name that may be kept.
     *
     * @param taken the names other villages have, compared without regard to case
     * @return the name, a typographic apostrophe made a plain one, or empty when the text is no
     *     name a village may carry
     */
    public static Optional<String> accepted(String text, Collection<String> taken) {
        Objects.requireNonNull(taken, "taken");
        String name = Objects.requireNonNull(text, "text").strip().replace('’', '\'');
        String lower = name.toLowerCase(Locale.ROOT);
        if (name.length() < MIN_CHARACTERS || name.length() > LanguageModelRequest.MAX_NAME_CHARACTERS
                || !NAME.matcher(name).matches() || NO_NAME.contains(lower) || lower.contains("minecraft")
                || ReplyGuard.violation(name, "").isPresent()
                || taken.stream().anyMatch(other -> other.strip().equalsIgnoreCase(name))) {
            return Optional.empty();
        }
        return Optional.of(name);
    }
}
