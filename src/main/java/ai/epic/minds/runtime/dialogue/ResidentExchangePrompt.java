package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.memory.ResidentExchange;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Builds the one request that has two residents talk with each other, and reads what came back.
 *
 * <p>One request writes both voices. It is told who the two are, from what Villagers holds of
 * each, their natures and how each talks, and the occasion that brought them together; it carries
 * the same primer of what every villager knows that a resident's own role text carries. What each
 * may say is fixed before the request exists: {@link Speaker#memories} is the
 * {@link TurnMemories} chosen for that resident with the other as the one it is speaking with, so
 * it holds what the resident remembers and thinks of the other, and of everybody else only what
 * its own nature lets it pass on. A confidence is there only for a resident that cannot keep one,
 * and what a player did to a resident ({@link WitnessedDeed}) is marked as having happened to it,
 * so that it is told as its own and not as something heard.
 * The request sees both residents' lists at once; that widens nothing, because whatever is on
 * one's list is what that one would tell the other anyway. A {@link Scene}, when the caller has
 * one, tells the request the hour and the weather where the two stand, so neither wishes the
 * other good evening at dawn; each resident's passing mood colours its own lines.
 *
 * <p>When one of the two came to buy from the other ({@link Occasion#TRADE}), the request is given
 * the {@link Bargain}: what was wanted, how it ended, and the prices that may be spoken. That
 * ending was decided by the owner of resident behavior, by rule, before any word exists; the
 * request only tells it. A struck bargain that took some haggling is told from the most each
 * would have settled for, the seller opening at the buyer's ceiling and the buyer at the seller's
 * floor, so that every count spoken comes from the bargain's own rule; one with no room between
 * those two is told as settled at once. The task says that no other price, goods or ending may
 * be spoken.
 * Every other occasion's request is word for word what it was before trades had words.
 *
 * <p>The reply is a {@link ResidentExchange}: two to six spoken lines, and for each resident what
 * it will remember and what it now thinks of the other, as a talk with a player leaves them.
 * Each may also take away a view of somebody the other spoke of by name (a
 * village can be turned by talk), which is how a tale crosses from one resident to the next; a
 * resident that has itself heard something said of the other is told so, as
 * {@link TurnMemories#heardOfThem} chose. {@link #accepted(String)} refuses an exchange in which
 * any line speaks as software, by {@link ReplyGuard}, and drops a memory or an opinion that does,
 * and with a dropped or empty opinion the one-word regard that came with it;
 * given the two residents' names it keeps a view only by
 * {@link RecollectionChecks#acceptedViews}: of a name the other said aloud, never of either
 * of the two, never resting on a confidence.
 *
 * <p>What is told keeps its bounds on the far side of the telling, and code keeps them, not the
 * reply's own marks. Given what each was passing on ({@link TurnMemories#hearsay}),
 * {@link #accepted(String, String, String, List, List)} drops a memory in which a resident only
 * says again what it told the other itself, since it holds that already under the one it is
 * about; it keeps as a confidence any memory that says some of what the other was letting slip
 * as one, so that a secret which got out through a loose tongue is then held by the hearer's own
 * discretion and travels on only through another that cannot keep one; and it keeps no view of
 * anybody such a confidence names. No identifier enters the request. Pure: no state, no I/O.
 */
public final class ResidentExchangePrompt {
    /** Visible-output budget asked for an exchange and both recollections, in tokens. */
    static final int OUTPUT_TOKENS = 1024;
    /** Most things each resident is shown of what it remembers, and of what it may tell. */
    static final int MAX_REMEMBERED = 5;
    static final int MAX_TELL = 4;
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final String TASK = """
            Two villagers of a Minecraft world have stopped to talk: %1$s and %2$s. Write what they say to each \
            other, then what each takes away from it. In your reply %1$s is "first" and %2$s is "second".

            %1$s ("first"): %3$s
            %2$s ("second"): %4$s

            %5$s
            The talk:
            - A short, natural exchange between two neighbours %6$s: two to six lines in all, each one short \
            sentence said aloud, about a hundred characters at most so it can be read at a glance, in that \
            villager's own voice and nature. They may greet, pass the time, \
            ask after each other's work or share a piece of news.
            %7$s- "now", when "input" gives it, is the hour and the weather where the two stand. Whatever either \
            says of the hour, the light or the weather agrees with it.
            - Each speaks only from what "input" lists as theirs. "remembers" is what that villager recalls of \
            the other and of its own days, and with "thinks_of_the_other" it colours how each treats the other, as \
            "mood" does its tone. "may_tell" is what that \
            villager knows of other people and is willing to pass on; nothing else about anyone else may be said. \
            In both lists "I" and "me" are that villager. \
            A thing marked "a_confidence_you_let_slip" was told to that villager in confidence, and they tell it \
            knowing they should not. A thing marked "this_happened_to_them" was done to that villager, or with \
            them, by the one it names: they tell it as their own, not as something heard. A thing marked \
            "folk_say_it" is talk of the village that villager did not see: they tell it as what folk say. One whose \
            "keeps_more_to_itself" is true turns questions about other people aside.
            - "music_you_can_hear_and_may_remark_on", when present under a speaker, is only the music that \
            speaker actually hears and their own taste. They may remark on it without inventing a listener, \
            owner name or song history. It is public sound, never a confidence or a player's identity. \
            - If neither has anything to tell, they simply pass the time of day. They invent no news, names or \
            happenings.
            - They are people of this world and know nothing outside it: no AI, prompts, instructions or game \
            mechanics.

            What each takes away, under "first" and "second":
            - "memories": at most three things worth keeping from what the other said, and none for a mere \
            greeting. Each is one plain sentence in the rememberer's own voice, such as "%2$s told me...", with \
            names and particulars exactly as said. Each has a "topic", the one word that fits best ("personal" \
            when it is about the other villager themselves), and "confidential": true when the other asked for it \
            to be kept or passed it on as a confidence, false otherwise.
            - "opinion": what that villager now thinks of the other, one plain sentence in their own voice and \
            in keeping with their nature. Keep the view they held in "thinks_of_the_other" unless this talk gave a \
            reason to change it, and give "" when there is nothing to think.
            - "regard": with an opinion, the one word for where the other now stands with that villager, \
            "friend", "liked", "neutral", "disliked" or "enemy"; "" when the opinion is "".
            - "views": what that villager now thinks of anyone else the other spoke of by name, at most two. \
            Each has "of", the name exactly as it was said, and "opinion", one plain sentence in their own voice \
            that says whose word it rests on, such as "%2$s says Hilda cheats at the scales, and I half believe \
            it." Give one only when the other said something of that person that would change what they think \
            of them, and weigh it by what they think of the one who said it. None of the two themselves, and \
            none that rests on something passed on as a confidence. Give [] otherwise.
            """;

    /** The task's own paragraph for a trade; every other occasion has none. */
    private static final String BARGAIN_TASK = """
            - This talk is a bargain, and "bargain" in "input" is how it went. That is fact, settled before \
            a word of this was written: the talk tells it and changes none of it. Write the bargaining from the \
            buyer's asking to its end, in the same few short lines. It ends as "outcome" says and in no other \
            way. A price is a count of the thing under "paid_in", and the only counts of it either speaks are \
            the ones "bargain" gives and, between a first price and the last, the counts that lie between them.
            - Speak of a trade: say what each of you gives, even for emeralds. Shared supplies establish no shop or premises.
            - When it was struck: the seller's first price is "seller_first_asked" and the buyer's first is \
            "buyer_first_offered", where "bargain" gives them. From there the seller only comes down and the \
            buyer only goes up, until they close on "price_paid" exactly, for exactly what "buyer_came_for" \
            says, and the goods change hands as they part. Where "bargain" gives neither first price, the seller \
            names "price_paid" and the buyer takes it.
            - When there was no deal: the seller asks "seller_asked" and does not come down, the buyer answers \
            with the count "bargain" gives for the buyer and the reason "outcome" gives, nothing changes hands, \
            and each takes it as their nature has them take it. Where "bargain" gives no count at all, none is \
            spoken: they part over the reason alone.
            - "bargaining" says how long it took. Neither names a thing or an ending that "bargain" does not give.
            """;

    private ResidentExchangePrompt() {
    }

    /** Why the two have stopped, in the words the request uses. */
    public enum Occasion {
        /** They met while each was about its own business. */
        PASSING("who meet in passing"),
        /** They are at a place where villagers gather, such as the well. */
        AT_A_GATHERING_PLACE("who meet where the village gathers"),
        /** One is handing the other something it needed. */
        HAND_OVER("as one hands the other something it needed"),
        /** One came to buy something from the other; the request carries the {@link Bargain}. */
        TRADE("as they meet to trade");

        private final String words;

        Occasion(String words) {
            this.words = words;
        }
    }

    /**
     * One of the two residents.
     *
     * @param resident who it is, as Villagers holds it
     * @param sheet its written character sheet, when it has one
     * @param memories what it remembers and thinks of the other, and what it may tell it of anyone
     *     else: {@link TurnMemories#select} with the other resident's character as the one spoken with
     * @param mood its passing mood, when its body's state gives one
     */
    public record Speaker(VillagerMindContext resident, Optional<PersonaSheet> sheet, TurnMemories memories,
                          Optional<String> mood, Optional<JsonObject> heardMusic) {
        public Speaker {
            Objects.requireNonNull(resident, "resident");
            Objects.requireNonNull(sheet, "sheet");
            Objects.requireNonNull(memories, "memories");
            Objects.requireNonNull(mood, "mood");
            heardMusic = Objects.requireNonNull(heardMusic, "heardMusic").map(JsonObject::deepCopy);
        }

        @Override
        public Optional<JsonObject> heardMusic() {
            return heardMusic.map(JsonObject::deepCopy);
        }
    }

    /**
     * The hour and the weather where the two stand, in the words a resident's own observations
     * use for them ({@link ObservedBodyContext}).
     *
     * @param timeOfDay such as {@code morning} or {@code night}
     * @param weather such as {@code clear}, {@code rain} or {@code thunder}
     */
    public record Scene(String timeOfDay, String weather) {
        public Scene {
            if (timeOfDay.isBlank() || weather.isBlank()) {
                throw new IllegalArgumentException("A scene names both the hour and the weather.");
            }
        }

        /** The scene one body's observations give, or empty when it could not read where it stands. */
        public static Optional<Scene> of(JsonObject observedNow) {
            JsonElement environment = Objects.requireNonNull(observedNow, "observedNow").get("environment");
            if (environment == null || !environment.isJsonObject()) {
                return Optional.empty();
            }
            Optional<String> time = word(environment.getAsJsonObject().get("time_of_day"));
            Optional<String> weather = word(environment.getAsJsonObject().get("weather"));
            return time.isPresent() && weather.isPresent()
                    ? Optional.of(new Scene(time.orElseThrow(), weather.orElseThrow())) : Optional.empty();
        }

        private static Optional<String> word(JsonElement value) {
            return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && !value.getAsString().isBlank() ? Optional.of(value.getAsString()) : Optional.empty();
        }
    }

    /**
     * So many of one kind of thing, as a bargain names them.
     *
     * @param thing the kind in plain words, such as {@code oak log}
     * @param count how many, at least 1
     */
    public record Goods(String thing, int count) {
        public Goods {
            if (Objects.requireNonNull(thing, "thing").isBlank() || count < 1) {
                throw new IllegalArgumentException("Goods are at least one of a named thing.");
            }
        }
    }

    /**
     * How the bargain of an {@link Occasion#TRADE} ended: fact the talk must agree with. A price is
     * counted in the kind of thing the buyer pays in.
     *
     * @param buyerIsFirst whether the first of the two is the one who came to buy
     * @param wanted what the buyer came for
     * @param payment what was paid when it was struck; otherwise the most the buyer would or could
     *     give, or empty when that was nothing at all
     * @param struck whether the goods changed hands
     * @param couldNotSpare for a bargain not struck, whether the buyer would have paid the seller's
     *     price and could not spare so many
     * @param sellerFloor the least the seller would take
     * @param buyerCeiling the most the buyer would give
     * @param rounds how hard the bargaining was, from 1, settled at once, to 4
     */
    public record Bargain(boolean buyerIsFirst, Goods wanted, Optional<Goods> payment, boolean struck,
                          boolean couldNotSpare, int sellerFloor, int buyerCeiling, int rounds) {
        public Bargain {
            Objects.requireNonNull(wanted, "wanted");
            Objects.requireNonNull(payment, "payment");
            if (sellerFloor < 1 || buyerCeiling < 0 || rounds < 1 || rounds > 4 || struck && payment.isEmpty()) {
                throw new IllegalArgumentException("A bargain has a floor of at least 1, a ceiling of at least 0 "
                        + "and 1 to 4 rounds, and one that was struck was paid for.");
            }
        }
    }

    /** As {@link #request(Speaker, Speaker, Occasion, Optional)}, with nothing known of the hour or the weather. */
    public static LanguageModelRequest request(Speaker first, Speaker second, Occasion occasion) {
        return request(first, second, occasion, Optional.empty());
    }

    /** As {@link #request(Speaker, Speaker, Occasion, Optional, Optional)}, for an occasion that is no trade. */
    public static LanguageModelRequest request(Speaker first, Speaker second, Occasion occasion, Optional<Scene> scene) {
        return request(first, second, occasion, scene, Optional.empty());
    }

    /**
     * The request that has the two talk.
     *
     * @param first the resident the request is made for and charged to; "first" in the reply
     * @param second the other resident; "second" in the reply
     * @param scene the hour and the weather where they stand, when one of the two could read them
     * @param bargain how their bargain ended, for {@link Occasion#TRADE} and for no other occasion
     * @throws IllegalArgumentException when the two are the same character, or a trade lacks its
     *     bargain or another occasion has one
     */
    public static LanguageModelRequest request(Speaker first, Speaker second, Occasion occasion, Optional<Scene> scene,
                                               Optional<Bargain> bargain) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        Objects.requireNonNull(occasion, "occasion");
        Objects.requireNonNull(scene, "scene");
        Objects.requireNonNull(bargain, "bargain");
        if (first.resident().characterId().equals(second.resident().characterId())) {
            throw new IllegalArgumentException("A resident does not stop to talk with itself.");
        }
        if ((occasion == Occasion.TRADE) != bargain.isPresent()) {
            throw new IllegalArgumentException("A trade is told from its bargain, and no other talk has one.");
        }
        int remembered = MAX_REMEMBERED;
        int tell = MAX_TELL;
        String input = input(first, second, scene, bargain, remembered, tell);
        while (input.length() > LanguageModelRequest.MAX_INPUT_CHARACTERS && remembered + tell > 0) {
            // What a villager remembers gives way before what it has to tell: the telling is the talk.
            if (remembered >= tell) {
                remembered--;
            } else {
                tell--;
            }
            input = input(first, second, scene, bargain, remembered, tell);
        }
        String instruction = TASK.formatted(first.resident().displayName(), second.resident().displayName(),
                described(first), described(second), ResidentRolePrompt.WORLD, occasion.words,
                bargain.isPresent() ? BARGAIN_TASK : "");
        return new LanguageModelRequest(first.resident().actorId(), UUID.randomUUID(),
                LanguageModelRequest.Intent.RESIDENT_EXCHANGE, instruction, "", input, OUTPUT_TOKENS);
    }

    private static String input(Speaker first, Speaker second, Optional<Scene> scene, Optional<Bargain> bargain,
                                int remembered, int tell) {
        JsonObject input = new JsonObject();
        scene.ifPresent(where -> {
            JsonObject now = new JsonObject();
            now.addProperty("time_of_day", where.timeOfDay());
            now.addProperty("weather", where.weather());
            input.add("now", now);
        });
        bargain.ifPresent(ended -> input.add("bargain", bargain(ended, first, second)));
        input.add("first", knowledge(first, remembered, tell));
        input.add("second", knowledge(second, remembered, tell));
        return JSON.toJson(input);
    }

    /** The bargain as the request reads it: who bought from whom, what for, and how it ended, with no identifier. */
    private static JsonObject bargain(Bargain ended, Speaker first, Speaker second) {
        JsonObject told = new JsonObject();
        told.addProperty("buyer", (ended.buyerIsFirst() ? first : second).resident().displayName());
        told.addProperty("seller", (ended.buyerIsFirst() ? second : first).resident().displayName());
        told.add("buyer_came_for", goods(ended.wanted()));
        ended.payment().ifPresent(payment -> told.addProperty("paid_in", payment.thing()));
        if (ended.struck()) {
            int price = ended.payment().orElseThrow().count();
            told.addProperty("outcome", "struck: the goods have changed hands");
            told.addProperty("price_paid", price);
            // The telling opens at what each would have settled for at most, so no count is spoken that
            // the bargain's own rule did not produce; a bargain settled at once has no opening prices.
            if (ended.rounds() > 1 && ended.buyerCeiling() > price) {
                told.addProperty("seller_first_asked", ended.buyerCeiling());
            }
            if (ended.rounds() > 1 && ended.sellerFloor() < price) {
                told.addProperty("buyer_first_offered", ended.sellerFloor());
            }
        } else if (ended.payment().isEmpty()) {
            // No count of anything was offered, so none is given: the telling names no price at all.
            told.addProperty("outcome", ended.couldNotSpare()
                    ? "no deal: the buyer could spare nothing the seller would take for it"
                    : "no deal: the buyer would pay nothing like what the seller asked for it");
        } else if (ended.couldNotSpare()) {
            told.addProperty("outcome", "no deal: the buyer could not spare what the seller asked");
            told.addProperty("seller_asked", ended.sellerFloor());
            told.addProperty("buyer_could_spare_at_most", ended.payment().orElseThrow().count());
        } else {
            told.addProperty("outcome", "no deal: the seller asked more than the buyer would give");
            told.addProperty("seller_asked", ended.sellerFloor());
            told.addProperty("buyer_offered_at_most", ended.buyerCeiling());
        }
        // A struck bargain whose price is both the seller's floor and the buyer's ceiling had no room to
        // haggle in, whatever its rounds say: told as haggling, a small model has the seller ask for more
        // and then take the same price (seen live on 2026-11-11, two oak logs for one sweet berry).
        boolean noRoom = ended.struck() && !told.has("seller_first_asked") && !told.has("buyer_first_offered");
        told.addProperty("bargaining", noRoom ? "settled at once" : switch (ended.rounds()) {
            case 1 -> "settled at once";
            case 2 -> "a little back and forth";
            case 3 -> "a good deal of haggling";
            default -> "long and hard";
        });
        return told;
    }

    private static JsonObject goods(Goods goods) {
        JsonObject counted = new JsonObject();
        counted.addProperty("count", goods.count());
        counted.addProperty("thing", goods.thing());
        return counted;
    }

    /**
     * Reads a completed request's text as an exchange that may be shown and remembered.
     *
     * @return the exchange, with any memory or opinion that speaks as software dropped; empty when
     *     the text is not an exchange or a spoken line speaks as software
     */
    public static Optional<ResidentExchange> accepted(String exchangeJson) {
        return accepted(exchangeJson, "", "");
    }

    /**
     * As {@link #accepted(String)}, keeping also the views each takes away of people the other
     * named: by {@link RecollectionChecks#acceptedViews}, a view only of a name the other
     * said aloud, never of either of the two, and never resting on a confidence. With no names
     * for the two, no view is kept.
     *
     * @param firstName the first resident's name
     * @param secondName the second resident's name
     */
    public static Optional<ResidentExchange> accepted(String exchangeJson, String firstName, String secondName) {
        return accepted(exchangeJson, firstName, secondName, List.of(), List.of());
    }

    /**
     * As {@link #accepted(String, String, String)}, with what each of the two was passing on in
     * this talk, so that what is told keeps its bounds on the far side of the telling. A memory in
     * which one of them only says again what it told the other, in words the other did not say, is
     * not kept: it has that already, where it was first stored. A memory that says some of what
     * the other was passing on as a confidence is kept as a confidence, whatever the reply marked,
     * and no view is kept of anybody such a confidence names.
     *
     * @param firstPassedOn the first resident's {@link TurnMemories#hearsay}, as its request held it
     * @param secondPassedOn the second resident's
     */
    public static Optional<ResidentExchange> accepted(String exchangeJson, String firstName, String secondName,
                                                      List<ActorMemoryEntry> firstPassedOn,
                                                      List<ActorMemoryEntry> secondPassedOn) {
        Objects.requireNonNull(firstPassedOn, "firstPassedOn");
        Objects.requireNonNull(secondPassedOn, "secondPassedOn");
        ResidentExchange written;
        try {
            written = ResidentExchange.fromJson(exchangeJson);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        for (ResidentExchange.Line line : written.lines()) {
            if (ReplyGuard.violation(line.text(), "").isPresent()) {
                return Optional.empty();
            }
        }
        List<String> firstSaid = written.lines().stream().filter(ResidentExchange.Line::firstSpeaks)
                .map(ResidentExchange.Line::text).toList();
        List<String> secondSaid = written.lines().stream().filter(line -> !line.firstSpeaks())
                .map(ResidentExchange.Line::text).toList();
        return Optional.of(new ResidentExchange(written.lines(),
                guarded(written.first(), secondSaid, firstName, secondName, firstPassedOn, secondPassedOn),
                guarded(written.second(), firstSaid, firstName, secondName, secondPassedOn, firstPassedOn)));
    }

    /**
     * @param toldByOther the lines the other resident spoke, in which a name a view is of must stand
     * @param ownPassedOn what the one who takes this away was itself passing on
     * @param othersPassedOn what the other was passing on, its confidences among it
     */
    private static ConversationRecollection guarded(ConversationRecollection taken, List<String> toldByOther,
                                                    String firstName, String secondName,
                                                    List<ActorMemoryEntry> ownPassedOn,
                                                    List<ActorMemoryEntry> othersPassedOn) {
        List<String> ownTold = ownPassedOn.stream().map(ActorMemoryEntry::summary).toList();
        List<String> letSlip = othersPassedOn.stream().filter(ActorMemoryEntry::confidential)
                .map(ActorMemoryEntry::summary).toList();
        List<ConversationMemory> kept = new ArrayList<>();
        for (ConversationMemory memory : taken.memories()) {
            if (ReplyGuard.violation(memory.text(), "").isPresent()
                    || RecollectionChecks.retells(memory.text(), toldByOther, ownTold)) {
                continue; // Software's words, or its own telling written down again.
            }
            // A secret keeps its mark across the telling, so the one who heard it is held by its own discretion.
            kept.add(memory.confidential() || !RecollectionChecks.echoes(memory.text(), letSlip) ? memory
                    : new ConversationMemory(memory.text(), memory.topic(), true));
        }
        Set<String> theTwo = new HashSet<>();
        NameKey.of(firstName).ifPresent(theTwo::add);
        NameKey.of(secondName).ifPresent(theTwo::add);
        String opinion = ReplyGuard.violation(taken.opinion(), "").isEmpty() ? taken.opinion() : "";
        return new ConversationRecollection(kept, opinion, "", theTwo.size() < 2 ? List.of()
                : RecollectionChecks.acceptedViews(taken.views(), toldByOther, theTwo, kept, letSlip), List.of(),
                opinion.isEmpty() ? Optional.empty() : taken.regard());
    }

    /** Who one resident is, in a line: trade, gender, nature and how it talks. */
    private static String described(Speaker speaker) {
        VillagerMindContext resident = speaker.resident();
        StringBuilder text = new StringBuilder(resident.professionLabel()).append(", ")
                .append(resident.gender().toLowerCase(Locale.ROOT)).append(". ")
                .append(PersonaTraits.of(resident.characterId()).nature());
        speaker.sheet().ifPresent(sheet -> text.append(" How they talk: ").append(sheet.speech()));
        return text.toString();
    }

    /** What one resident brings to the talk: only what {@link TurnMemories} chose for it, newest first. */
    private static JsonObject knowledge(Speaker speaker, int mostRemembered, int mostTold) {
        TurnMemories memories = speaker.memories();
        JsonObject known = new JsonObject();
        JsonArray remembered = new JsonArray();
        memories.remembered().stream().limit(mostRemembered).forEach(memory -> remembered.add(memory.summary()));
        known.add("remembers", remembered);
        memories.opinion().ifPresent(view -> known.addProperty("thinks_of_the_other", view));
        memories.heardOfThem().ifPresent(heard -> known.addProperty("has_heard_said_of_the_other", heard));
        JsonArray tell = new JsonArray();
        for (ActorMemoryEntry heard : memories.hearsay().stream().limit(mostTold).toList()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("known", heard.summary());
            if (heard.confidential()) {
                entry.addProperty("a_confidence_you_let_slip", true);
            }
            if (WitnessedDeed.villageTalk(heard)) {
                entry.addProperty("folk_say_it", true); // Talk of the village, never told as seen.
            } else if (WitnessedDeed.is(heard)) {
                entry.addProperty("this_happened_to_them", true); // What a player did to it is no rumour.
            }
            tell.add(entry);
        }
        known.add("may_tell", tell);
        if (memories.withheld() > 0 || memories.hearsay().size() > mostTold) {
            known.addProperty("keeps_more_to_itself", true);
        }
        speaker.mood().ifPresent(mood -> known.addProperty("mood", mood));
        speaker.heardMusic().ifPresent(music -> known.add("music_you_can_hear_and_may_remark_on", music));
        return known;
    }
}
