package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationMemory;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The memories one turn's prompt may hold, chosen for whoever the character is speaking with: a
 * player, or another resident.
 *
 * <p>This is where a resident's gossip is decided, in code and before any prompt exists, so that
 * no wording can talk a model out of it: a memory that is not chosen here is never shown to the
 * model. {@link #select} sorts a character's recalled memories three ways. What it remembers of
 * the one in front of it, confidences included, and what its own body lived through are
 * {@link #remembered}. What it knows of <em>anyone else</em>, player or resident, is
 * {@link #hearsay}, and only as far as its nature allows. The same rule holds when the one in
 * front of it is another resident, so what a player told one resident reaches a second resident,
 * and through it anyone else, only by way of residents whose nature lets it pass:
 *
 * <ul>
 * <li>{@link Trait#GOSSIP} sets how much and about what. At the lowest level nothing about another
 * player is passed on; then one thing on a subject the character likes to talk about; then two, on
 * those subjects or about the person themselves; then four and six on any subject.</li>
 * <li>{@link Trait#DISCRETION} sets what becomes of a confidence. A character in the middle or
 * above never has another player's confidence in its prompt. A loose-tongued one lets a single
 * confidence through, and one that cannot keep a secret lets through any that its gossip reaches.
 * </li>
 * <li>With sharing switched off by the operator, nothing about another player is passed on by
 * anyone.</li>
 * </ul>
 *
 * <p>What a player did to the character, an attack or a trade, is a memory made from an event
 * and stored with that player but without a name. It is sorted like any other memory of that
 * player, and {@link WitnessedDeed} gives it its words for this listener on the way: the one who
 * did it is told of it as their own doing, and anyone else by the name the character knows that
 * player by, or as another traveller's. A deed alone is not a meeting: {@link #metBefore} is about talk.
 * What the one in front of it did comes first in {@link #remembered} and has places of its own,
 * {@value #MAX_DEEDS} at most, each deed told once with how often it happened, so that a player
 * who trades every morning does not crowd out what they said.
 *
 * <p>Hearsay says who it is about. A player who gave no name is "the traveller" in every memory
 * of them, which to the one being answered would read as themselves, so {@link ToldOfOthers}
 * words what was chosen: each other player by the name they gave or as another traveller, a
 * third and so on, never as the listener.
 *
 * <p>What a character thinks of a player is a memory too, stored under the topic
 * {@link ConversationRecollection#OPINION} each time a conversation changes it. Only the newest
 * opinion of each player counts and older ones are passed over. Its opinion of the player in
 * front of it is {@link #opinion}, set apart from what it remembers because it colours the whole
 * talk; its opinion of someone else is hearsay about that person, and passes or not as anything
 * about the person themselves would. {@link #metBefore} says whether it remembers this player at
 * all.
 *
 * <p>Of the one in front of it a character may remember more than a prompt holds. The newest
 * {@value #NEWEST_OF_PLAYER} always have a place. The other places go first to older memories
 * that bear on the line being answered, those sharing most of its words first, and then to the
 * merely newer, so a player who asks after a horse named weeks ago is not answered from this
 * morning's small talk alone. The match is by words, with no model in it, and only among the
 * memories storage returned, which for the one being answered is all it keeps of them, however
 * long ago they last spoke and whatever it has heard from others since. What the body lived
 * through fills what is left of {@value #MAX_REMEMBERED}.
 *
 * <p>A confidence is not spoken in public. When somebody besides the one being answered is
 * within hearing, what that one told the character in confidence is left out of
 * {@link #remembered} and counted in {@link #unspoken}, so the prompt can say there is something
 * it will not speak of here without holding a word of it. The same discretion that guards other
 * people's confidences decides: a loose-tongued character still lets one out, and one that
 * cannot keep a secret all of them.
 *
 * <p>A character knows a player only by the name that player gave it (no
 * nametag). A name is a memory too, stored under the topic {@link ConversationRecollection#NAME}
 * when a conversation in which the player gave one is remembered. {@link #names} holds the
 * newest name of the one in front of it, any earlier names the same player gave, and the newest
 * name of every other player it knows one for, which is how it can tell who stands nearby;
 * {@link PeopleKnown} reads them from the recalled memories. A
 * name is told once and kept: storage never drops the newest name a player gave for that
 * player's later talk, so nothing here has it stored again. A name row is never shown as a memory
 * and never passed on as hearsay: what is told of somebody travels in the words of the memory
 * itself.
 *
 * <p>What a character is told about somebody may change what it thinks of them (the maintainer,
 * 2026-11-10: a village can be turned by talk). Such a view is a memory under the topic
 * {@link ConversationRecollection#REPUTE} whose counterpart is {@link NameKey#id} of a name, so
 * it is a view of whoever goes by that name. When the one in front of the character goes by it,
 * by a name they gave or, for another resident, by their own, the newest such view is
 * {@link #heardOfThem}: what it has heard said of them. It counts only while it is newer than
 * the character's own {@link #opinion} of them, so one who has since talked the character round
 * is judged by that, and a newer tale raises it again; and not at all with sharing switched off.
 * A view of anybody else is talk about that person, passed on or not as its opinion of them
 * would be. What it thinks of the people it can name, for the request that remembers a
 * conversation in which they may come up, is {@link MemoryRequestHints#thoughtOfNamed}.
 *
 * <p>Somebody asked after by name comes to mind first. When the line being answered holds the
 * name of another player the character knows, or a name it has only heard things said of, what
 * it knows of that person is put ahead of newer talk of anybody else before the hearsay is
 * chosen ({@link PeopleKnown#askedAfter}), and storage was asked for it by the same name when the
 * turn's memories were recalled, so it is there however long ago it was learned. Nothing about
 * what may be said changes: a character that tells nothing of people still tells nothing, and
 * the one asked after is then first among those it knows and says nothing of, or first in what
 * it offers for pay.
 *
 * <p>A conversation memory that names no player was written before memories recorded whose talk
 * they came from. It cannot be attributed, so it is left out altogether rather than shown to
 * everyone. {@link #withheld} counts what the character knows of others and keeps to itself, so
 * the prompt can let it decline instead of denying: everything its nature rules out, and for a
 * character that is slow to talk of others also what it knows beyond the little it will say. For
 * a gossip, what merely did not fit this turn is not kept back and is not counted. {@link #eager}
 * says whether it is a gossip by nature, which decides how readily it brings hearsay up. Candidates keep their recall
 * order, newest first. This value is immutable and reads nothing; whether a memory is true is not
 * its concern.
 *
 * <p>A character that says nothing of somebody still knows them (it may admit it
 * knows a person while saying nothing of them). Told only that it keeps things back, and not
 * about whom, a model asked after a name answered that it knew no such person. {@link #silentOf}
 * therefore holds the names, and only the names, of the other players the character knows by a
 * name they gave and holds some memory of, when this turn's prompt says nothing else of them:
 * none of them is in {@link #hearsay}, {@link #bought} or {@link #forPay}. It is whoever the
 * character's nature keeps to itself, and for a gossip also whoever did not fit this turn. A
 * player who gave no name, a view kept under a name alone and another resident are never in it,
 * and with sharing switched off it is empty: then a character speaks of no other player at all.
 *
 * <p>Some of what a character keeps back it will tell for pay. {@link PaidTalk}
 * sorts everything that would be counted in {@link #withheld}: what the one it is speaking with
 * has paid to hear of is {@link #bought} and is told; what it would tell of a player it can name
 * is {@link #forPay}, which holds who and the price and not a word of the thing itself; and only
 * the rest is still {@link #withheld}. Paid for is what was paid for in this conversation, and
 * what the character knew of a player when this same one paid to hear of them in an earlier
 * conversation: a sale leaves a receipt among the character's memories
 * ({@link PaidTalk#RECEIPT}), which is read here for the one being answered and, like a name, is
 * never shown as a memory or passed on. Nothing is for pay with sharing switched off, or in a turn
 * in which the character cannot accept anything from the player ({@link PaidTalk.Market}, which
 * also carries what moves the price that turn); what is already paid for is told in such a turn
 * all the same, and with sharing switched off nothing is. A character whose nature sells nothing
 * ({@link PaidTalk#sells} false) and that keeps somebody back is marked {@link #takesNoPay}, so
 * the prompt says so: on 2026-11-14 one such, offered pay, named a price no hand-over could meet.
 *
 * <p>A one-word regard ({@link ConversationRecollection#REGARD} and
 * {@link ConversationRecollection#RESIDENT_REGARD}) is never shown or passed on: it is for
 * {@link ResidentRelations}, as a name is for {@link #names}.
 *
 * <p>When older memories of the one being answered have been folded into what the character knows
 * of them ({@link MemoryFold}), the newest fold is remembered in place of the memories it covers;
 * a fold is never passed on, and talk of that player to anyone else still comes from the memories.
 *
 * <p>A promise to or from the one being answered is not among {@link #remembered}: the turn shows
 * the open ones apart ({@link Dealings}). A promise, or the line that settled one, of anybody else
 * is talk about that person, and is passed on only as anything {@code personal} is.
 *
 * @param remembered what the character remembers of this player and of its own life, newest first
 * @param hearsay what it knows of other players and will pass on, newest first
 * @param eager whether it likes passing such things on, so may bring one up unasked
 * @param withheld how many things it knows of other players and keeps to itself
 * @param opinion what it thinks of the player it is speaking with, when it has formed a view
 * @param metBefore whether it remembers anything of that player
 * @param unspoken how many things that player told it in confidence that it will not speak of
 *     while others can hear
 * @param names what the character knows people as
 * @param heardOfThem what it has heard others say of the one it is speaking with, while that still counts
 * @param forPay whom it would tell of for pay, and its price for each
 * @param bought what it knows of others that the one it is speaking with has paid to hear, newest first
 * @param silentOf the names of those it knows and says nothing of this turn, newest first
 * @param takesNoPay whether its nature sells nothing it knows of others while it keeps somebody
 *     back this turn; never with anything in {@link #forPay}
 */
public record TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                           int withheld, Optional<String> opinion, boolean metBefore, int unspoken, Names names,
                           Optional<String> heardOfThem, List<PaidTalk.Offer> forPay,
                           List<ActorMemoryEntry> bought, List<String> silentOf, boolean takesNoPay) {
    /**
     * The topics of memories that are never shown in a prompt or passed on: a name, a receipt for
     * paid talk, a one-word regard and an agreed meeting, each read by its own owner.
     */
    static final Set<String> HIDDEN = Set.of(ai.epic.minds.memory.PlayerMeeting.TOPIC, ConversationRecollection.NAME, PaidTalkReceipt.TOPIC,
            ConversationRecollection.REGARD, ConversationRecollection.RESIDENT_REGARD, ai.epic.minds.memory.AppointmentAgreement.TOPIC);
    /**
     * Of what the one being answered told the character, what it may say with somebody else in
     * hearing: a confidence is not for other ears, unless the character cannot hold its tongue (a
     * loose-tongued one lets one slip, one that cannot keep a secret all of them). The one rule for
     * every confidence of the speaker's that a prompt with listeners could hold, promises included
     * ({@link Dealings#block}).
     */
    static List<ActorMemoryEntry> aloud(List<ActorMemoryEntry> ofThem, PersonaTraits nature) {
        int slips = switch (nature.level(Trait.DISCRETION)) {
            case VERY_LOW -> Integer.MAX_VALUE;
            case LOW -> 1;
            case MIDDLE, HIGH, VERY_HIGH -> 0;
        };
        List<ActorMemoryEntry> aloud = new ArrayList<>();
        for (ActorMemoryEntry memory : ofThem) {
            if (!memory.confidential() || slips-- > 0) {
                aloud.add(memory);
            }
        }
        return aloud;
    }

    /** Most memories a smaller prompt holds ({@link #lean}). */
    static final int LEAN_REMEMBERED = 6;
    /** Most hearsay a smaller prompt holds. */
    static final int LEAN_HEARSAY = 2;

    /**
     * The same choice cut to a smaller prompt, for pacing's length step: the first
     * {@link #LEAN_REMEMBERED} memories and {@link #LEAN_HEARSAY} pieces of hearsay as chosen, and
     * everything else as it was. Nothing is added, so the gossip rule still holds.
     */
    public TurnMemories lean() {
        return new TurnMemories(remembered.subList(0, Math.min(remembered.size(), LEAN_REMEMBERED)),
                hearsay.subList(0, Math.min(hearsay.size(), LEAN_HEARSAY)), eager, withheld, opinion, metBefore,
                unspoken, names, heardOfThem, forPay, bought, silentOf, takesNoPay);
    }

    /** Most names in {@link #silentOf}. */
    static final int MAX_SILENT_OF = 8;
    /**
     * The subject a character must like, or be a great gossip, to pass on village talk: it is talk of
     * who is building what ({@code PersonaTraits.SUBJECT_TOPICS}).
     */
    static final String VILLAGE_TALK_SUBJECT = "building";

    /**
     * The names a character has been given, by the players who gave them.
     *
     * @param ofThisOne the newest name the one it is speaking with gave it, if any
     * @param earlier other names that same one gave it before, newest first, at most {@link #MAX_EARLIER}
     * @param ofOthers the newest name of each other player it knows one for
     */
    public record Names(Optional<String> ofThisOne, List<String> earlier, Map<UUID, String> ofOthers) {
        /** Nobody has given this character a name. */
        public static final Names NONE = new Names(Optional.empty(), List.of(), Map.of());
        /** Most earlier names kept of one player. */
        static final int MAX_EARLIER = 2;

        public Names {
            Objects.requireNonNull(ofThisOne, "ofThisOne");
            ofThisOne = ofThisOne.map(ai.epic.minds.runtime.text.PlayerText::filtered).filter(name -> !name.isBlank());
            earlier = earlier.stream().map(ai.epic.minds.runtime.text.PlayerText::filtered).filter(name -> !name.isBlank()).toList();
            Map<UUID, String> filtered = new java.util.HashMap<>();
            ofOthers.forEach((id, name) -> {
                String kept = ai.epic.minds.runtime.text.PlayerText.filtered(name);
                if (!kept.isBlank()) {
                    filtered.put(id, kept);
                }
            });
            ofOthers = Map.copyOf(filtered);
        }
    }

    /** Nothing remembered and nothing to pass on. */
    public static final TurnMemories NONE = new TurnMemories(List.of(), List.of(), false, 0);
    /**
     * Memories of each kind asked of storage for a turn, from which the prompt's few are chosen.
     * Storage keeps and returns what was said, what players did and what the body lived through
     * apart, and beside the newest of each it returns as many of what it keeps of the one being
     * answered and the names of the people it remembers, so a turn is handed several times this
     * many.
     */
    public static final int CANDIDATES = 64;
    /** Most entries in {@link #remembered} that are what was said to the character or what it lived through. */
    public static final int MAX_REMEMBERED = 8;
    /** Most entries in {@link #remembered} that are what the one in front of it did, which come first. */
    public static final int MAX_DEEDS = 3;
    /** Most of those that are memories of the player, so that what the body lived through keeps a place. */
    static final int MAX_OF_PLAYER = 6;
    /** How many of the newest memories of the player are kept whatever is being talked about. */
    static final int NEWEST_OF_PLAYER = 3;
    /** Words too common to say what a line is about. */
    private static final Set<String> SMALL_WORDS = Set.of("the", "and", "you", "your", "yours", "what", "was", "were",
            "with", "that", "this", "these", "those", "have", "has", "had", "for", "are", "did", "does", "about", "there",
            "they", "them", "their", "then", "when", "where", "who", "whom", "how", "why", "can", "could", "would",
            "should", "will", "tell", "told", "know", "knew", "remember", "again", "from", "into", "not", "but", "any",
            "some", "said", "say", "ever", "just", "still", "been", "being", "its", "his", "her", "him", "she", "our",
            "out", "all", "one", "too", "very", "more", "much", "many", "mine");

    /** Memories and hearsay for a player the character has formed no view of and does not know. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld) {
        this(remembered, hearsay, eager, withheld, Optional.empty(), false);
    }

    /** Memories chosen with nobody else in hearing, so nothing is left unspoken. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, 0);
    }

    /** Memories of a character that has been given no name by anybody. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore, int unspoken) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, unspoken, Names.NONE);
    }

    /** Memories of a character that has heard nothing said of the one it is speaking with. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore, int unspoken, Names names) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, unspoken, names, Optional.empty());
    }

    /** Memories of a character that tells nothing of anybody for pay. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore, int unspoken, Names names,
                        Optional<String> heardOfThem) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, unspoken, names, heardOfThem, List.of(),
                List.of());
    }

    /** Memories of a character with nobody it knows and says nothing of. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore, int unspoken, Names names,
                        Optional<String> heardOfThem, List<PaidTalk.Offer> forPay, List<ActorMemoryEntry> bought) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, unspoken, names, heardOfThem, forPay, bought,
                List.of());
    }

    /** Memories of a character whose nature would take pay, or that keeps nobody back. */
    public TurnMemories(List<ActorMemoryEntry> remembered, List<ActorMemoryEntry> hearsay, boolean eager,
                        int withheld, Optional<String> opinion, boolean metBefore, int unspoken, Names names,
                        Optional<String> heardOfThem, List<PaidTalk.Offer> forPay, List<ActorMemoryEntry> bought,
                        List<String> silentOf) {
        this(remembered, hearsay, eager, withheld, opinion, metBefore, unspoken, names, heardOfThem, forPay, bought,
                silentOf, false);
    }

    public TurnMemories {
        Objects.requireNonNull(opinion, "opinion");
        Objects.requireNonNull(names, "names");
        Objects.requireNonNull(heardOfThem, "heardOfThem");
        remembered = List.copyOf(remembered);
        hearsay = List.copyOf(hearsay);
        forPay = List.copyOf(forPay);
        bought = List.copyOf(bought);
        silentOf = List.copyOf(silentOf);
        if (withheld < 0 || unspoken < 0) {
            throw new IllegalArgumentException("A character cannot withhold fewer than no memories.");
        }
        if (hearsay.stream().anyMatch(memory -> memory.counterpart().isEmpty())
                || bought.stream().anyMatch(memory -> memory.counterpart().isEmpty())) {
            throw new IllegalArgumentException("Hearsay is what the character knows of somebody it can name.");
        }
        if (takesNoPay && !forPay.isEmpty()) {
            throw new IllegalArgumentException("One that takes no pay for talk offers nothing for pay.");
        }
    }

    /** These memories as the character's own, with nothing known of anyone else. */
    public static TurnMemories of(List<ActorMemoryEntry> remembered) {
        return new TurnMemories(remembered, List.of(), false, 0);
    }

    /** As {@link #select(List, UUID, PersonaTraits, boolean, String)}, with no line being answered. */
    public static TurnMemories select(List<ActorMemoryEntry> recalled, UUID speakingWith, PersonaTraits nature,
                                      boolean sharing) {
        return select(recalled, speakingWith, nature, sharing, "");
    }

    /** As {@link #select(List, UUID, PersonaTraits, boolean, String, boolean)}, with nobody else in hearing. */
    public static TurnMemories select(List<ActorMemoryEntry> recalled, UUID speakingWith, PersonaTraits nature,
                                      boolean sharing, String said) {
        return select(recalled, speakingWith, nature, sharing, said, false);
    }

    /**
     * Chooses what a turn's prompt may hold.
     *
     * @param recalled the character's memories as storage returned them, newest first
     * @param speakingWith the player, or the other resident's character, it is speaking with
     * @param nature the character's nature, whose gossip and discretion decide the hearsay
     * @param sharing false when the operator has switched sharing between players off
     * @param said the line being answered, which decides which older memories of that one come to
     *     mind; empty when there is none
     * @param overheard whether somebody besides the one it is speaking with can hear the reply
     */
    public static TurnMemories select(List<ActorMemoryEntry> recalled, UUID speakingWith, PersonaTraits nature,
                                      boolean sharing, String said, boolean overheard) {
        return select(recalled, speakingWith, nature, sharing, said, overheard, Optional.empty());
    }

    /**
     * As {@link #select(List, UUID, PersonaTraits, boolean, String, boolean)}, for one the character
     * knows by a name nobody had to give it: another resident.
     *
     * @param knownName that one's name, under which what is said of them is kept
     */
    public static TurnMemories select(List<ActorMemoryEntry> recalled, UUID speakingWith, PersonaTraits nature,
                                      boolean sharing, String said, boolean overheard, Optional<String> knownName) {
        return select(recalled, speakingWith, nature, sharing, said, overheard, knownName, PaidTalk.Market.CLOSED);
    }

    /**
     * As {@link #select(List, UUID, PersonaTraits, boolean, String, boolean, Optional)}, for a turn in
     * which the character may be paid for what it knows of others.
     *
     * @param market whether it can accept anything from the one it is speaking with this turn, and
     *     what moves its price
     */
    public static TurnMemories select(List<ActorMemoryEntry> recalled, UUID speakingWith, PersonaTraits nature,
                                      boolean sharing, String said, boolean overheard, Optional<String> knownName,
                                      PaidTalk.Market market) {
        UUID player = Objects.requireNonNull(speakingWith, "speakingWith");
        Objects.requireNonNull(nature, "nature");
        Objects.requireNonNull(said, "said");
        Objects.requireNonNull(knownName, "knownName");
        Objects.requireNonNull(market, "market");
        List<ActorMemoryEntry> ofThem = new ArrayList<>();
        List<ActorMemoryEntry> theirDeeds = new ArrayList<>();
        List<ActorMemoryEntry> lived = new ArrayList<>();
        List<ActorMemoryEntry> ofOthers = new ArrayList<>();
        Set<UUID> viewsSeen = new HashSet<>();
        Optional<String> opinion = Optional.empty();
        // First what it knows people as: whom a view kept under a name is of depends on it.
        PeopleKnown people = PeopleKnown.of(recalled, player);
        Optional<String> knownAs = people.names().ofThisOne();
        boolean metBefore = knownAs.isPresent() || recalled.stream().anyMatch(memory ->
                memory.source().kind() == ai.epic.minds.memory.ActorMemorySource.Kind.OBSERVED_EVENT
                        && memory.topic().filter(ai.epic.minds.memory.PlayerMeeting.TOPIC::equals).isPresent()
                        && memory.counterpart().filter(player::equals).isPresent());
        Map<UUID, String> namesOfOthers = people.names().ofOthers();
        List<ActorMemoryEntry> receipts = people.receipts(); // Of what this one paid to hear before, newest first.
        Set<UUID> theirNames = people.goingBy(knownName);
        String heard = null;
        int heardAt = -1;
        int opinionAt = Integer.MAX_VALUE;
        int index = -1;
        List<ActorMemoryEntry> itsOwn = new ArrayList<>(); // Of this one and of its own life, as recalled.
        // What it knows of this one, folded from older memories of them: shown in their place, to them alone.
        Optional<ActorMemoryEntry> fold = MemoryFold.newest(recalled, player);
        for (ActorMemoryEntry stored : recalled) {
            index++;
            if (stored.counterpart().isEmpty()) {
                // An unattributed conversation memory could be anyone's words: it is shown to nobody.
                if (stored.source().kind() == ActorMemorySource.Kind.OBSERVED_EVENT) {
                    lived.add(stored);
                    itsOwn.add(stored);
                }
                continue;
            }
            UUID with = stored.counterpart().orElseThrow();
            if (stored.topic().filter(HIDDEN::contains).isPresent()) {
                // What it knows someone as, what it was paid to tell and where someone stands with it in one
                // word: never a memory to show or pass on.
                continue;
            }
            if (with.equals(player) && stored.topic().filter(ai.epic.minds.memory.ConversationMemory.PROMISE::equals).isPresent()) {
                continue; // A promise to or from this one is shown with what passes between them (Dealings), once.
            }
            if (stored.topic().filter(ai.epic.minds.memory.ConversationRecollection.ACQUAINTANCE::equals).isPresent()) {
                if (fold.filter(newest -> newest == stored).isPresent()) {
                    metBefore = true;
                    ofThem.add(stored);
                    itsOwn.add(stored);
                }
                continue; // Never passed on, and an older fold gave way to the newer.
            }
            if (with.equals(player) && fold.filter(newest -> MemoryFold.covers(newest, stored, player)).isPresent()) {
                continue; // Folded into what it knows of them.
            }
            // What a player did is stored without a name. To the one who did it, it is told as theirs here;
            // of anybody else it is worded with the rest of the hearsay, once that is chosen.
            boolean deed = WitnessedDeed.is(stored);
            ActorMemoryEntry memory = deed && with.equals(player) ? WitnessedDeed.toTheOneWhoDidIt(stored) : stored;
            boolean repute = memory.topic().filter(ConversationRecollection.REPUTE::equals).isPresent();
            if (repute && theirNames.contains(with)) {
                // What it has heard of the very one in front of it is not news to pass on to them.
                if (heard == null && sharing) {
                    heard = memory.summary();
                    heardAt = index;
                }
                continue;
            }
            boolean view = repute || memory.topic().filter(ConversationRecollection.OPINION::equals).isPresent();
            if (view && !viewsSeen.add(with)) {
                continue; // An older opinion of the same player: the newest one replaced it.
            }
            if (!with.equals(player)) {
                ofOthers.add(memory);
            } else if (view) {
                opinion = Optional.of(memory.summary());
                opinionAt = index;
                metBefore = true;
            } else if (WitnessedDeed.livedThrough(memory)) {
                theirDeeds.add(memory); // To have been struck by someone is not to have talked with them.
            } else if (deed) {
                // What folk say they did is something it recalls of them, not something between them.
                ofThem.add(memory);
                itsOwn.add(memory);
            } else {
                metBefore = true;
                ofThem.add(memory);
                itsOwn.add(memory);
            }
        }
        ofOthers = WitnessedDeed.gathered(ofOthers);
        Set<UUID> askedAfter = people.askedAfter(said);
        if (!askedAfter.isEmpty()) {
            // Whoever the line asks after by name comes to mind before newer talk of anybody else.
            List<ActorMemoryEntry> rest = new ArrayList<>();
            List<ActorMemoryEntry> first = new ArrayList<>();
            for (ActorMemoryEntry memory : ofOthers) {
                (askedAfter.contains(memory.counterpart().orElseThrow()) ? first : rest).add(memory);
            }
            first.addAll(rest);
            ofOthers = first;
        }
        int unspoken = 0;
        if (overheard) {
            List<ActorMemoryEntry> aloud = aloud(ofThem, nature);
            unspoken = ofThem.size() - aloud.size();
            ofThem = aloud;
        }
        Set<ActorMemoryEntry> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        kept.addAll(toMind(ofThem, said));
        kept.addAll(lived.subList(0, Math.min(lived.size(), MAX_REMEMBERED - kept.size())));
        // What this one did has places of its own, so that a trade every morning cannot crowd out what they said.
        List<ActorMemoryEntry> remembered = new ArrayList<>(
                WitnessedDeed.gathered(theirDeeds).stream().limit(MAX_DEEDS).toList());
        itsOwn.stream().filter(kept::contains).forEach(remembered::add);
        Level gossip = nature.level(Trait.GOSSIP);
        int most = !sharing ? 0 : switch (gossip) {
            case VERY_LOW -> 0;
            case LOW -> 1;
            case MIDDLE -> 2;
            case HIGH -> 4;
            case VERY_HIGH -> 6;
        };
        int confidences = switch (nature.level(Trait.DISCRETION)) {
            case VERY_LOW -> most;
            case LOW -> 1;
            case MIDDLE, HIGH, VERY_HIGH -> 0;
        };
        Set<String> subjects = new HashSet<>(nature.favouriteTopics());
        if (gossip == Level.MIDDLE) {
            subjects.add(ConversationMemory.PERSONAL);
        }
        boolean anySubject = sharing && (gossip == Level.HIGH || gossip == Level.VERY_HIGH);
        List<ActorMemoryEntry> hearsay = new ArrayList<>();
        List<ActorMemoryEntry> keptBack = new ArrayList<>(); // In recall order, with what did not fit.
        for (ActorMemoryEntry memory : ofOthers) {
            // What it thinks of someone is talk about the person themselves; village talk is of who builds what.
            String topic = memory.topic().map(word -> word.equals(ConversationRecollection.OPINION)
                    || word.equals(ConversationRecollection.REPUTE) || word.equals(ai.epic.minds.memory.ConversationMemory.PROMISE)
                    || word.equals(ai.epic.minds.memory.ConversationRecollection.PROMISE_SETTLED) ? ConversationMemory.PERSONAL
                    : word.equals(ActorMemoryEntry.VILLAGE_TALK_TOPIC) ? VILLAGE_TALK_SUBJECT : word).orElse("other");
            if (most == 0 || (!anySubject && !subjects.contains(topic))) {
                keptBack.add(memory);
            } else if (memory.confidential() && confidences == 0) {
                keptBack.add(memory);
            } else if (hearsay.size() == most) {
                // One who says little of others keeps the rest to itself; a gossip simply has more to tell another time.
                if (!anySubject) {
                    keptBack.add(memory);
                }
            } else {
                if (memory.confidential()) {
                    confidences--;
                }
                hearsay.add(memory);
            }
        }
        // Of what it keeps back, some is told for pay, and some this one has already paid for: in this
        // conversation, or in an earlier one that left a receipt saying whom it was about and when.
        Map<UUID, Instant> paidBefore = new HashMap<>();
        for (ActorMemoryEntry receipt : sharing ? receipts : List.<ActorMemoryEntry>of()) {
            for (UUID other : namesOfOthers.keySet()) {
                if (!paidBefore.containsKey(other) && PaidTalkReceipt.isAbout(receipt, other)) {
                    paidBefore.put(other, receipt.source().occurredAt()); // The newest sale about them.
                }
            }
        }
        PaidTalk.Sorted paid = PaidTalk.sort(nature, keptBack, namesOfOthers,
                sharing ? market : PaidTalk.Market.CLOSED, paidBefore);
        // Those it knows by a name they gave and holds something of, about whom this prompt says nothing
        // else: it may own to knowing them and no more. Not with sharing switched off.
        Set<UUID> spokenOf = new HashSet<>();
        hearsay.forEach(memory -> spokenOf.add(memory.counterpart().orElseThrow()));
        paid.bought().forEach(memory -> spokenOf.add(memory.counterpart().orElseThrow()));
        paid.offers().forEach(offer -> spokenOf.add(offer.about()));
        List<String> silentOf = new ArrayList<>();
        for (ActorMemoryEntry memory : sharing ? ofOthers : List.<ActorMemoryEntry>of()) {
            UUID about = memory.counterpart().orElseThrow();
            String name = namesOfOthers.get(about);
            if (name == null || name.isBlank() || !spokenOf.add(about) || silentOf.size() == MAX_SILENT_OF) {
                continue;
            }
            String known = name.strip();
            // A name the prompt already speaks of, or already lists, is said once.
            if (paid.offers().stream().noneMatch(offer -> PaidTalk.sameName(offer.name(), known))
                    && silentOf.stream().noneMatch(listed -> PaidTalk.sameName(listed, known))) {
                silentOf.add(known);
            }
        }
        // Who each thing is about is said in words that cannot mean the one being answered.
        hearsay = ToldOfOthers.worded(hearsay, namesOfOthers, knownName.isPresent());
        return new TurnMemories(remembered, hearsay, anySubject && !hearsay.isEmpty(), paid.kept(), opinion,
                metBefore, unspoken, people.names(),
                // Its own later judgement of them outweighs what it was told before.
                heard != null && heardAt < opinionAt ? Optional.of(heard) : Optional.empty(), paid.offers(),
                ToldOfOthers.worded(paid.bought(), namesOfOthers, knownName.isPresent()), silentOf,
                sharing && !PaidTalk.sells(nature) && (paid.kept() > 0 || !silentOf.isEmpty()));
    }

    /**
     * Which memories of the one in front of it come to mind for this line: the newest always,
     * then older ones that share words with what was said, then the merely newer.
     */
    private static List<ActorMemoryEntry> toMind(List<ActorMemoryEntry> ofThem, String said) {
        if (ofThem.size() <= MAX_OF_PLAYER) {
            return ofThem;
        }
        List<ActorMemoryEntry> chosen = new ArrayList<>(ofThem.subList(0, NEWEST_OF_PLAYER));
        List<ActorMemoryEntry> older = ofThem.subList(NEWEST_OF_PLAYER, ofThem.size());
        Set<String> asked = words(said);
        // The sort is stable, so among memories that match equally the newer one still comes first.
        older.stream().filter(memory -> shared(asked, memory) > 0)
                .sorted(Comparator.comparingInt((ActorMemoryEntry memory) -> -shared(asked, memory)))
                .limit(MAX_OF_PLAYER - NEWEST_OF_PLAYER).forEach(chosen::add);
        for (ActorMemoryEntry memory : older) {
            if (chosen.size() == MAX_OF_PLAYER) {
                break;
            }
            if (chosen.stream().noneMatch(taken -> taken == memory)) {
                chosen.add(memory);
            }
        }
        return chosen;
    }

    /** How many of the line's words a memory shares, counting a word and its longer forms as one. */
    private static int shared(Set<String> asked, ActorMemoryEntry memory) {
        Set<String> held = words(memory.summary());
        int count = 0;
        for (String word : asked) {
            for (String other : held) {
                String shorter = word.length() <= other.length() ? word : other;
                String longer = shorter == word ? other : word;
                if (word.equals(other) || (shorter.length() >= 4 && longer.startsWith(shorter))) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    /** The words of a text that say what it is about: three letters or more, and not the commonest. */
    private static Set<String> words(String text) {
        Set<String> words = new HashSet<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{Nd}]+")) {
            if (word.length() >= 3 && !SMALL_WORDS.contains(word)) {
                words.add(word);
            }
        }
        return words;
    }

    /** How many of the things passed on were told in confidence. */
    public int confidencesPassedOn() {
        return (int) hearsay.stream().filter(ActorMemoryEntry::confidential).count();
    }
}
