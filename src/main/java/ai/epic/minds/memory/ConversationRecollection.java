package ai.epic.minds.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What a character takes away from one conversation, as a model wrote it when the conversation
 * ended: up to {@link ConversationMemory#MAX_PER_CONVERSATION} memories, and what the character
 * now thinks of the player it was talking with.
 *
 * <p>The opinion is one plain sentence in the character's own voice, at most
 * {@link ConversationMemory#MAX_TEXT_CHARACTERS}, or empty when the talk gave no reason to think
 * anything of the player. It is stored as a memory of its own under the topic {@link #OPINION},
 * which no model can give a memory: only this field becomes one. So what a character thinks of a
 * player is kept, pruned and passed on by the same rules as everything else it remembers.
 *
 * <p>A resident knows a player only by the name that player gave it. The
 * name is what the model read the player to have called themselves in this conversation, at
 * most {@link #MAX_NAME_CHARACTERS}, or empty; it may be false, and whoever stores it first
 * checks that the player's own words held it. It too is stored as a memory of its own, under
 * the topic {@link #NAME}, which no model can give a memory. A talk between two residents asks
 * for no name, so the member may be absent from the wire form and is then empty.
 *
 * <p>What a character is told about somebody else may change what it thinks of them (the maintainer,
 * 2026-11-10: a village can be turned by talk). {@code views} are those: at most
 * {@link #MAX_VIEWS}, each of a name as it was said and one sentence in the character's voice.
 * A view is stored as a memory under the topic {@link #REPUTE}, with {@link NameKey#id} of its
 * name as the counterpart, so it is a view of whoever goes by that name. Whoever stores it
 * first checks that the name was said by the one talked with and that nothing told in
 * confidence stands behind it.
 *
 * <p>A promise between the character and a player stays open until a later talk settles it
 * (roadmap item 21). The request is shown the open ones as {@code p1}, {@code p2}, and
 * {@code settled} says which of them this talk showed kept or given up, at most
 * {@link #MAX_SETTLED}; whoever stores it matches the id to the promise it was shown, so a
 * settling is tied to its promise by code and never by the model's wording.
 *
 * <p>With the opinion comes a {@link Regard}, one word for where the one talked with stands with
 * the character (roadmap item 22), or none; whoever stores it keeps it only with an opinion. It is
 * the bounded value Villagers may later act on, never a sentence any prompt shows.
 *
 * <p>When a request is given older memories of the player to fold (roadmap item 24), {@code
 * knownOfThem} is what the character knows of that person from them, a few sentences on one line,
 * or empty; whoever stores it checks that one was asked for and that it fits a stored memory.
 *
 * <p>A {@link Meeting} is a time of day and one of the places the request offered at which the
 * two agreed in this talk to meet (roadmap item 21, appointments), or none; whoever stores it
 * checks the place was offered and that both were said.
 *
 * <p>{@link #fromJson} and {@link #toJson} are the wire form between a provider's reply and its
 * caller, one JSON object with the members {@code memories} and {@code opinion} and, when they
 * are not empty, {@code name}, {@code views}, {@code settled}, {@code regard},
 * {@code known_of_them} and {@code meeting} (its {@code where} and {@code when}; both empty for none). This value checks shape only: an
 * opinion is the character's view, never a fact about the player. Immutable; reads nothing.
 *
 * @param memories what will be remembered, in the order given
 * @param opinion what the character now thinks of the player, or empty
 * @param name the name the player gave for themselves in the conversation, or empty
 * @param views what the character now thinks of others who were talked about by name
 * @param settled the open promises this talk showed kept or given up
 * @param regard where the one talked with now stands with the character, if the reply said
 * @param knownOfThem what the character knows of the player from the memories it was given to fold, or empty
 * @param meeting where and when the two agreed to meet, if they did
 */
public record ConversationRecollection(List<ConversationMemory> memories, String opinion, String name,
                                       List<View> views, List<Settled> settled, Optional<Regard> regard,
                                       String knownOfThem, Optional<Meeting> meeting) {
    /**
     * A meeting agreed in a talk: a place by the label the request offered it under and a time of day.
     *
     * @param where the place's label, as offered
     * @param when one of {@link #WHENS}
     */
    public record Meeting(String where, String when) {
        /** The times of day a meeting may be set for: never at dusk or by night. */
        public static final List<String> WHENS = List.of("morning", "noon", "afternoon");
        /** Longest place label kept. */
        public static final int MAX_WHERE_CHARACTERS = 64;

        public Meeting {
            where = Objects.requireNonNull(where, "where").strip();
            Objects.requireNonNull(when, "when");
            if (where.isEmpty() || where.length() > MAX_WHERE_CHARACTERS || !WHENS.contains(when)
                    || where.codePoints().anyMatch(value -> Character.isISOControl(value)
                    || Character.getType(value) == Character.LINE_SEPARATOR
                    || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
                throw new IllegalArgumentException("A meeting is a plain place label and a time of day.");
            }
        }
    }

    /** Where somebody stands with a character, warmest first, as one word on the wire. */
    public enum Regard {
        FRIEND, LIKED, NEUTRAL, DISLIKED, ENEMY;

        /** The word for it on the wire and in storage. */
        public String word() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /**
         * One step from this regard toward another, the most one talk may move it (team-lead,
         * 2026-11-15: code, not the model, caps how far one conversation moves a regard).
         */
        public Regard toward(Regard wanted) {
            int step = Integer.compare(wanted.ordinal(), ordinal());
            return values()[ordinal() + step];
        }

        /** The worse of this regard and another. */
        public Regard worse(Regard other) {
            return ordinal() >= other.ordinal() ? this : other;
        }

        /** The regard a word names, if it names one. */
        public static Optional<Regard> of(String word) {
            for (Regard regard : values()) {
                if (regard.word().equals(word)) {
                    return Optional.of(regard);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * An open promise the talk settled.
     *
     * @param promise its id as the request showed it, {@code p1} for the first
     * @param kept true when it was kept, false when it came to nothing or was called off
     */
    public record Settled(String promise, boolean kept) {
        public Settled {
            Objects.requireNonNull(promise, "promise");
            if (!promise.matches("p[1-9]")) {
                throw new IllegalArgumentException("A promise is named by the id it was shown with.");
            }
        }

        /** Which of the open promises shown it is, from 0. */
        public int index() {
            return promise.charAt(1) - '1';
        }
    }

    /**
     * What the character now thinks of somebody who was talked about.
     *
     * @param of that person's name as it was said
     * @param opinion one plain sentence in the character's own voice
     */
    public record View(String of, String opinion) {
        public View {
            of = Objects.requireNonNull(of, "of").strip();
            opinion = Objects.requireNonNull(opinion, "opinion").strip();
            if (of.isEmpty() || of.length() > MAX_NAME_CHARACTERS || opinion.isEmpty()
                    || opinion.length() > ConversationMemory.MAX_TEXT_CHARACTERS
                    || (of + opinion).codePoints().anyMatch(value -> Character.isISOControl(value)
                    || Character.getType(value) == Character.LINE_SEPARATOR
                    || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
                throw new IllegalArgumentException("A view is a name and one plain sentence within their bounds.");
            }
        }

        /**
         * The view as the sentence that is stored and later shown: the opinion itself when it
         * holds the name it is of, else the opinion with that name before it, within a memory's
         * length.
         */
        public String sentence() {
            if (NameKey.of(of).filter(opinion.toLowerCase(java.util.Locale.ROOT)::contains).isPresent()) {
                return opinion;
            }
            String named = "Of " + of + ": " + opinion;
            return named.length() <= ConversationMemory.MAX_TEXT_CHARACTERS ? named
                    : named.substring(0, ConversationMemory.MAX_TEXT_CHARACTERS);
        }
    }

    /** The topic a stored view of somebody talked about carries. It is not one of {@link ConversationMemory#TOPICS}. */
    public static final String REPUTE = "repute";
    /**
     * Longest {@link #knownOfThem} a reply may carry. A fold longer than a stored memory is dropped
     * by whoever stores it, not taken as a reason to throw the whole reply, and its talk, away.
     */
    public static final int MAX_KNOWN_OF_THEM_CHARACTERS = 2_000;
    /** Most views one conversation leaves. */
    public static final int MAX_VIEWS = 2;
    /** Most open promises a request is shown, and so most one talk settles. */
    public static final int MAX_SETTLED = 2;
    /**
     * The topic a stored {@link Regard} of a player carries, its word as the summary, beside the
     * opinion it came with. Not one of {@link ConversationMemory#TOPICS}; never shown in a prompt.
     */
    public static final String REGARD = "regard";
    /** The same for a regard of another resident, kept apart so that a reader never takes one for a player's. */
    public static final String RESIDENT_REGARD = "resident_regard";
    /** Code-owned consolidated private knowledge of one player; no model-assigned ordinary memory topic. */
    public static final String ACQUAINTANCE = "acquaintance";
    /** Code-owned closing topic; the original promise itself uses ConversationMemory.PROMISE. */
    public static final String PROMISE_SETTLED = "promise_settled";
    /** How long an accepted promise remains eligible for follow-up. */
    public static final java.time.Duration PROMISE_OPEN_FOR = java.time.Duration.ofDays(7);

    /** Exact closing receipt source, independent of prose retention or model wording. */
    public static java.util.UUID settledPromiseSourceId(java.util.UUID promiseSourceId) {
        return java.util.UUID.nameUUIDFromBytes(("epicai-minds/promise-settled/" + Objects.requireNonNull(promiseSourceId))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The topic a stored opinion carries. It is not one of {@link ConversationMemory#TOPICS}. */
    public static final String OPINION = "opinion";
    /** The topic a stored name carries: what a player told the character to call them. Not one of {@link ConversationMemory#TOPICS}. */
    public static final String NAME = "name";
    /** The longest name kept. */
    public static final int MAX_NAME_CHARACTERS = 40;
    /** Nothing remembered and nothing thought. */
    public static final ConversationRecollection NOTHING = new ConversationRecollection(List.of(), "");
    private static final Set<String> REQUIRED = Set.of("memories", "opinion");
    private static final Set<String> MEMBERS = Set.of("memories", "opinion", "name", "views", "settled", "regard",
            "known_of_them", "meeting");

    /** A recollection in which no name was given. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion) {
        this(memories, opinion, "");
    }

    /** A recollection in which nobody else was talked about. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion, String name) {
        this(memories, opinion, name, List.of());
    }

    /** A recollection that settles no promise. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion, String name,
                                    List<View> views) {
        this(memories, opinion, name, views, List.of());
    }

    /** A recollection that gives no regard. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion, String name,
                                    List<View> views, List<Settled> settled) {
        this(memories, opinion, name, views, settled, Optional.empty());
    }

    /** A recollection that folds nothing. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion, String name,
                                    List<View> views, List<Settled> settled, Optional<Regard> regard) {
        this(memories, opinion, name, views, settled, regard, "");
    }

    /** A recollection in which no meeting was agreed. */
    public ConversationRecollection(List<ConversationMemory> memories, String opinion, String name,
                                    List<View> views, List<Settled> settled, Optional<Regard> regard,
                                    String knownOfThem) {
        this(memories, opinion, name, views, settled, regard, knownOfThem, Optional.empty());
    }

    public ConversationRecollection {
        Objects.requireNonNull(meeting, "meeting");
        memories = List.copyOf(memories);
        views = List.copyOf(views);
        settled = List.copyOf(settled);
        Objects.requireNonNull(regard, "regard");
        knownOfThem = Objects.requireNonNull(knownOfThem, "knownOfThem").strip();
        if (knownOfThem.length() > MAX_KNOWN_OF_THEM_CHARACTERS || knownOfThem.codePoints().anyMatch(value ->
                Character.isISOControl(value) || Character.getType(value) == Character.LINE_SEPARATOR
                        || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("What is known of them is one plain line within its bound.");
        }
        if (views.size() > MAX_VIEWS) {
            throw new IllegalArgumentException("Too many views.");
        }
        if (settled.size() > MAX_SETTLED
                || settled.stream().map(Settled::promise).distinct().count() < settled.size()) {
            throw new IllegalArgumentException("Too many settled promises, or one settled twice.");
        }
        opinion = Objects.requireNonNull(opinion, "opinion").strip();
        name = Objects.requireNonNull(name, "name").strip();
        if (name.length() > MAX_NAME_CHARACTERS || name.codePoints().anyMatch(value ->
                Character.isISOControl(value) || Character.getType(value) == Character.LINE_SEPARATOR
                        || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("A name is one plain line of at most " + MAX_NAME_CHARACTERS
                    + " characters.");
        }
        if (memories.size() > ConversationMemory.MAX_PER_CONVERSATION) {
            throw new IllegalArgumentException("Too many conversation memories.");
        }
        if (opinion.length() > ConversationMemory.MAX_TEXT_CHARACTERS || opinion.codePoints().anyMatch(value ->
                Character.isISOControl(value) || Character.getType(value) == Character.LINE_SEPARATOR
                        || Character.getType(value) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("An opinion is one plain line of at most "
                    + ConversationMemory.MAX_TEXT_CHARACTERS + " characters.");
        }
    }

    /** The wire form: {@code {"memories":[...],"opinion":"..."}}, with {@code "name":"..."} after them when one was given. */
    public String toJson() {
        JsonArray list = new JsonArray();
        memories.forEach(memory -> list.add(memory.toJsonObject()));
        JsonObject json = new JsonObject();
        json.add("memories", list);
        json.addProperty("opinion", opinion);
        if (!name.isEmpty()) {
            json.addProperty("name", name);
        }
        if (!views.isEmpty()) {
            JsonArray held = new JsonArray();
            for (View view : views) {
                JsonObject item = new JsonObject();
                item.addProperty("of", view.of());
                item.addProperty("opinion", view.opinion());
                held.add(item);
            }
            json.add("views", held);
        }
        if (!settled.isEmpty()) {
            JsonArray closed = new JsonArray();
            for (Settled promise : settled) {
                JsonObject item = new JsonObject();
                item.addProperty("promise", promise.promise());
                item.addProperty("outcome", promise.kept() ? "kept" : "dropped");
                closed.add(item);
            }
            json.add("settled", closed);
        }
        regard.ifPresent(standing -> json.addProperty("regard", standing.word()));
        if (!knownOfThem.isEmpty()) {
            json.addProperty("known_of_them", knownOfThem);
        }
        meeting.ifPresent(agreed -> {
            JsonObject item = new JsonObject();
            item.addProperty("where", agreed.where());
            item.addProperty("when", agreed.when());
            json.add("meeting", item);
        });
        return json.toString();
    }

    /**
     * Reads a recollection from its wire form, or from a model's reply in that shape.
     *
     * @throws IllegalArgumentException when the text is not that object or a part breaks its bounds
     */
    public static ConversationRecollection fromJson(String text) {
        Objects.requireNonNull(text, "text");
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(text);
        } catch (JsonParseException malformed) {
            throw new IllegalArgumentException("A conversation's recollection is one JSON object.");
        }
        if (!parsed.isJsonObject() || !parsed.getAsJsonObject().keySet().containsAll(REQUIRED)
                || !MEMBERS.containsAll(parsed.getAsJsonObject().keySet())) {
            throw new IllegalArgumentException("A conversation's recollection has its members and no others.");
        }
        JsonObject object = parsed.getAsJsonObject();
        JsonElement opinion = object.get("opinion");
        JsonElement name = object.get("name");
        if (!object.get("memories").isJsonArray() || !opinion.isJsonPrimitive()
                || !opinion.getAsJsonPrimitive().isString()
                || (name != null && (!name.isJsonPrimitive() || !name.getAsJsonPrimitive().isString()))) {
            throw new IllegalArgumentException("A recollection member has the wrong type.");
        }
        List<ConversationMemory> memories = new ArrayList<>();
        for (JsonElement element : object.getAsJsonArray("memories")) {
            memories.add(ConversationMemory.fromJsonElement(element));
        }
        List<View> views = new ArrayList<>();
        JsonElement held = object.get("views");
        if (held != null) {
            if (!held.isJsonArray()) {
                throw new IllegalArgumentException("A recollection member has the wrong type.");
            }
            for (JsonElement element : held.getAsJsonArray()) {
                if (!element.isJsonObject() || !element.getAsJsonObject().keySet().equals(Set.of("of", "opinion"))
                        || !string(element.getAsJsonObject().get("of"))
                        || !string(element.getAsJsonObject().get("opinion"))) {
                    throw new IllegalArgumentException("A view has exactly a name and an opinion.");
                }
                views.add(new View(element.getAsJsonObject().get("of").getAsString(),
                        element.getAsJsonObject().get("opinion").getAsString()));
            }
        }
        List<Settled> settled = new ArrayList<>();
        JsonElement closed = object.get("settled");
        if (closed != null) {
            if (!closed.isJsonArray()) {
                throw new IllegalArgumentException("A recollection member has the wrong type.");
            }
            for (JsonElement element : closed.getAsJsonArray()) {
                if (!element.isJsonObject() || !element.getAsJsonObject().keySet().equals(Set.of("promise", "outcome"))
                        || !string(element.getAsJsonObject().get("promise"))
                        || !string(element.getAsJsonObject().get("outcome"))
                        || !Set.of("kept", "dropped").contains(element.getAsJsonObject().get("outcome").getAsString())) {
                    throw new IllegalArgumentException("A settled promise has exactly its id and an outcome.");
                }
                settled.add(new Settled(element.getAsJsonObject().get("promise").getAsString(),
                        element.getAsJsonObject().get("outcome").getAsString().equals("kept")));
            }
        }
        JsonElement standing = object.get("regard");
        if (standing != null && (!string(standing) || (!standing.getAsString().isEmpty()
                && Regard.of(standing.getAsString()).isEmpty()))) {
            throw new IllegalArgumentException("A regard is one of its words, or empty.");
        }
        JsonElement known = object.get("known_of_them");
        if (known != null && !string(known)) {
            throw new IllegalArgumentException("A recollection member has the wrong type.");
        }
        return new ConversationRecollection(memories, opinion.getAsString(), name == null ? "" : name.getAsString(),
                views, settled, standing == null ? Optional.empty() : Regard.of(standing.getAsString()),
                known == null ? "" : known.getAsString(), meeting(object.get("meeting")));
    }

    /** The meeting member: absent, or both parts empty, for none. */
    private static Optional<Meeting> meeting(JsonElement element) {
        if (element == null) {
            return Optional.empty();
        }
        if (!element.isJsonObject() || !element.getAsJsonObject().keySet().equals(Set.of("where", "when"))
                || !string(element.getAsJsonObject().get("where")) || !string(element.getAsJsonObject().get("when"))) {
            throw new IllegalArgumentException("A meeting has exactly a place and a time of day.");
        }
        String where = element.getAsJsonObject().get("where").getAsString().strip();
        String when = element.getAsJsonObject().get("when").getAsString();
        return where.isEmpty() && when.isEmpty() ? Optional.empty() : Optional.of(new Meeting(where, when));
    }

    private static boolean string(JsonElement element) {
        return element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }
}
