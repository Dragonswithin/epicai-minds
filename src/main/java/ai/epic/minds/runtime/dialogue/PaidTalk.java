package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PaidTalkReceipt;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What a character tells of another player only for pay, and its price: the ground between what
 * its nature passes on freely and what it never tells (a player may pay a
 * resident for what it knows about another player).
 *
 * <p>{@link TurnMemories#select} hands {@link #sort} everything the character knows of other
 * people and keeps back this turn, and this owner divides it three ways, in code and before any
 * prompt exists. What is about a player the listener has already paid to hear of in this
 * conversation is {@link Sorted#bought} and is told now. For each other player the character can
 * name and would talk of for pay there is one {@link Offer}: who, how many things and the price.
 * The rest is {@link Sorted#kept} and is never told. Nothing kept back for pay is shown to a
 * model before it is paid for: a prompt holds only whom it is about and what it costs, so no
 * wording can talk a character out of it, and the model's word is never proof of payment
 * ({@link ConversationActions} unlocks a telling only when the behavior owner reports the
 * hand-over done).
 *
 * <p>Who sells is the character's nature. One that does not talk of people behind their backs
 * ({@link Trait#GOSSIP} at its lowest) sells nothing, and neither does one generous to a fault,
 * which takes no pay for talk. A confidence is sold only by a character that cannot keep one
 * anyway, {@link Trait#DISCRETION} low or lowest: pay buys more of what such a one lets slip, and
 * nobody else's discretion is bent by it, so a confidence can leak through no more residents than
 * it could before. Only what it knows of a player who gave it a name can be sold, since the
 * buyer has to ask after somebody: a memory of a nameless traveller, and a view kept under a name
 * alone, stay kept. One payment buys the newest {@value #MAX_TOLD} things about one player.
 *
 * <p>The price is counted in emeralds, the coin of every village, and is worked out here, never
 * by a model: the player is asked for exactly this much. Every number it is worked out from is
 * EpicAI-Core's, read for the turn as a {@link Tariff} (every factor that scales
 * a price lives in Core's config), and none is a constant here. It starts from the character's
 * nature, a base for its {@link Trait#SHREWDNESS} and something more for a tight-fisted one,
 * multiplied when a confidence is among what is sold. It is not fixed (emeralds
 * are easy for a player to come by, so the price has to move with the economy). A character that
 * already holds emeralds wants more of them for the same talk, a step more for every coin it
 * carries up to a purse limit, so where players pay freely the price climbs and where a character
 * has spent its coin it falls back; the operator's scale moves every such price; and so does what
 * talk is worth against an emerald in Core's economy, which is one at base and moves with players'
 * trades there ({@link Market}). With Core's shipped settings and its economy at base, every price
 * is what this plugin asked before it read Core: one emerald for little shrewdness, up to four for
 * the most, one more when tight-fisted, doubled for a confidence, half as much again for every
 * eight coins carried up to 64, and never more than one stack.
 *
 * <p>A sale is remembered, so that the one who paid is not asked again for the same thing in a
 * later conversation. When the hand-over is reported done, {@link ConversationActions} has a
 * receipt stored for the character with the buyer as its counterpart, under the topic
 * {@link PaidTalkReceipt#TOPIC}, which no model can give a memory. Its line is the name the telling was sold
 * under, and whom it was about is kept in its source id ({@link PaidTalkReceipt#source}), so the line holds no
 * identifier. A receipt is never shown as a memory and never passed on. {@link TurnMemories}
 * reads the receipts of the one being answered and hands {@link #sort} the time of the newest
 * sale about each player ({@link PaidTalkReceipt#isAbout}): what the character knew of that player by then is
 * told to that buyer without another payment, the newest {@value #MAX_TOLD} things of it, and
 * only what it has learned since is offered again. What is paid for is told whether or not the
 * character can be paid this turn. Pure and stateless.
 */
public final class PaidTalk {
    /** Most receipts of one buyer read for a turn, the newest: an older sale than that is forgotten. */
    static final int MAX_RECEIPTS = 8;
    /** Most players a prompt lists as ones the character would talk of for pay. */
    static final int MAX_OFFERS = 4;
    /** Most things one payment buys about one player, the newest first. */
    public static final int MAX_TOLD = 3;
    /** The item a telling is paid in. */
    public static final String COIN = "minecraft:emerald";
    /** The most coins one hand-over can ask: one stack, whatever Core's settings allow. */
    static final int ONE_HAND_OVER = 64;
    /**
     * How far below one half a price may fall and still round up: the products of Core's factors
     * are not exact in binary, and a price that is a half in decimal must never round down.
     */
    private static final double HALF_TOLERANCE = 1e-9;

    private PaidTalk() {
    }

    /**
     * What a character would tell of one player for pay.
     *
     * @param about the player it is about
     * @param name the name that player gave the character, which is how a buyer asks after them
     * @param things how many things one payment buys
     * @param knownThrough latest stored fact on this immutable offer; payment never buys facts learned later
     * @param emeralds the price of them together
     */
    public record Offer(UUID about, String name, int things, int emeralds, Instant knownThrough) {
        public Offer {
            Objects.requireNonNull(about, "about");
            Objects.requireNonNull(knownThrough, "knownThrough");
            Objects.requireNonNull(name, "name");
            if (name.isBlank() || things < 1 || things > MAX_TOLD || emeralds < 1) {
                throw new IllegalArgumentException("An offer names somebody, some things and a price.");
            }
        }
    }

    /**
     * The numbers one turn's prices are worked out from, as EpicAI-Core's economy gave them
     * ({@link TalkEconomy} reads them; the keys are {@code economy.factors.minds.*} in Core's
     * {@code config.yml}, which documents and bounds each). Core refuses a configuration that
     * lacks one or holds one out of its range; this record checks only what a price needs to be a
     * number at all.
     *
     * @param baseByShrewdness emeralds at base for a telling, by the character's shrewdness, one
     *     for every level
     * @param tightFistedExtra added to the base for a character of the lowest generosity
     * @param confidenceMultiplier multiplies the price when a confidence is among what is sold
     * @param purseStepPercent how much each coin the character carries raises the price, in percent
     * @param purseMaxCoins coins carried beyond this many raise it no further
     * @param maxPrice the most a telling costs, in emeralds; at most one hand-over's stack
     * @param scalePercent the operator's scale of every such price, in percent
     * @param talkPerEmerald what talk is worth against an emerald in Core's economy: one at base
     */
    public record Tariff(Map<Level, Double> baseByShrewdness, double tightFistedExtra, double confidenceMultiplier,
                         double purseStepPercent, double purseMaxCoins, double maxPrice, double scalePercent,
                         double talkPerEmerald) {
        public Tariff {
            baseByShrewdness = Map.copyOf(Objects.requireNonNull(baseByShrewdness, "baseByShrewdness"));
            for (Level level : Level.values()) {
                Double base = baseByShrewdness.get(level);
                if (base == null || !(base > 0) || base.isInfinite()) {
                    throw new IllegalArgumentException("A base price is needed for every level of shrewdness.");
                }
            }
            if (!(tightFistedExtra >= 0) || !(confidenceMultiplier > 0) || !(purseStepPercent >= 0)
                    || !(purseMaxCoins >= 0) || !(maxPrice >= 1) || maxPrice > ONE_HAND_OVER
                    || !(scalePercent > 0) || !(talkPerEmerald > 0) || Double.isInfinite(tightFistedExtra)
                    || Double.isInfinite(confidenceMultiplier) || Double.isInfinite(purseStepPercent)
                    || Double.isInfinite(purseMaxCoins) || Double.isInfinite(scalePercent)
                    || Double.isInfinite(talkPerEmerald)) {
                throw new IllegalArgumentException("A talk price needs finite, positive factors and a most of 1.."
                        + ONE_HAND_OVER + " emeralds.");
            }
        }

        /** The emeralds at base for a telling by a character of this shrewdness. */
        double base(Level shrewdness) {
            return baseByShrewdness.get(shrewdness);
        }
    }

    /**
     * What bears on a sale in one turn besides the character's nature.
     *
     * @param open whether the character can be paid at all this turn: sharing is on, it may accept
     *     things from the one it is speaking with, and Core's economy gave the turn its prices
     * @param coinsCarried how many emeralds it carries, which is how little one more is worth to it
     * @param tariff what its prices are worked out from this turn; null exactly when not open
     */
    public record Market(boolean open, int coinsCarried, Tariff tariff) {
        /** A turn in which nothing is for pay. */
        public static final Market CLOSED = new Market(false, 0, null);

        public Market {
            if (coinsCarried < 0 || open != (tariff != null)) {
                throw new IllegalArgumentException("A purse holds no less than nothing, and a market is open "
                        + "exactly when it has prices.");
            }
        }
    }

    /**
     * A telling paid for, as {@link ConversationActions} hands it on when the hand-over is
     * reported done.
     *
     * @param requestId the behavior owner's id of the take that paid for it, which names the sale
     *     wherever it is counted
     * @param offer what was sold, to whom it was about and for how much
     */
    public record Sale(UUID requestId, Offer offer) {
        public Sale {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(offer, "offer");
        }
    }

    /**
     * What became of everything a character kept back this turn.
     *
     * @param bought what the listener has paid to hear, in this conversation or an earlier one, as
     *     stored: each player's things together, newest first
     * @param offers what it would tell for pay, one entry for each player it can name
     * @param kept how many things it keeps to itself whatever is offered
     */
    record Sorted(List<ActorMemoryEntry> bought, List<Offer> offers, int kept) {
        Sorted {
            bought = List.copyOf(bought);
            offers = List.copyOf(offers);
        }
    }

    /**
     * Divides what a character keeps back into what was bought, what is for sale and what is not.
     *
     * @param nature the character's nature
     * @param keptBack what it knows of other people and does not pass on freely, newest first
     * @param names the name each other player gave the character, for those who gave one
     * @param market whether it can be paid this turn, and what moves its price
     * @param paidBefore for each player this listener paid to hear of in an earlier conversation,
     *     when it last did: what the character had stored of them by then is paid for
     */
    static Sorted sort(PersonaTraits nature, List<ActorMemoryEntry> keptBack, Map<UUID, String> names,
                       Market market, Map<UUID, Instant> paidBefore) {
        Objects.requireNonNull(nature, "nature");
        Objects.requireNonNull(names, "names");
        Objects.requireNonNull(market, "market");
        Objects.requireNonNull(paidBefore, "paidBefore");
        if (!sells(nature)) {
            return new Sorted(List.of(), List.of(), keptBack.size());
        }
        boolean confidences = sellsConfidences(nature);
        Map<UUID, List<ActorMemoryEntry>> paid = new LinkedHashMap<>();
        Map<UUID, List<ActorMemoryEntry>> unpaid = new LinkedHashMap<>();
        int kept = 0;
        for (ActorMemoryEntry memory : keptBack) {
            UUID about = memory.counterpart().orElseThrow();
            String name = names.get(about);
            if (name == null || name.isBlank() || (memory.confidential() && !confidences)) {
                kept++;
                continue;
            }
            Instant sold = paidBefore.get(about);
            boolean paidAlready = sold != null && !memory.committedAt().isAfter(sold);
            List<ActorMemoryEntry> things = (paidAlready ? paid : unpaid).computeIfAbsent(about, ignored -> new ArrayList<>());
            if (things.size() < MAX_TOLD) {
                things.add(memory);
            } else {
                kept++; // More than one payment buys.
            }
        }
        // What was paid for is told even in a turn in which the character can accept nothing.
        List<ActorMemoryEntry> bought = new ArrayList<>();
        paid.values().forEach(bought::addAll);
        List<Offer> offers = new ArrayList<>();
        for (Map.Entry<UUID, List<ActorMemoryEntry>> subject : unpaid.entrySet()) {
            List<ActorMemoryEntry> things = subject.getValue();
            String name = names.get(subject.getKey()).strip();
            if (market.open() && offers.size() < MAX_OFFERS
                    && offers.stream().noneMatch(offer -> sameName(offer.name(), name))) {
                // Two players who go by one name cannot be told apart by a buyer: only the first is offered.
                offers.add(new Offer(subject.getKey(), name, things.size(),
                        price(nature, things.stream().anyMatch(ActorMemoryEntry::confidential), market),
                        things.stream().map(ActorMemoryEntry::committedAt).max(Instant::compareTo).orElseThrow()));
            } else {
                kept += things.size();
            }
        }
        return new Sorted(bought, offers, kept);
    }

    /** Whether two names would be heard as one by somebody asking after them. */
    public static boolean sameName(String one, String other) {
        return one.strip().toLowerCase(Locale.ROOT).equals(other.strip().toLowerCase(Locale.ROOT));
    }

    /** Whether this character takes pay for talk about other people at all. */
    static boolean sells(PersonaTraits nature) {
        return nature.level(Trait.GOSSIP) != Level.VERY_LOW && nature.level(Trait.GENEROSITY) != Level.VERY_HIGH;
    }

    /** Whether a confidence is among what it sells: only for a character that cannot keep one anyway. */
    static boolean sellsConfidences(PersonaTraits nature) {
        return switch (nature.level(Trait.DISCRETION)) {
            case VERY_LOW, LOW -> true;
            case MIDDLE, HIGH, VERY_HIGH -> false;
        };
    }

    /**
     * The emeralds this character asks for what it knows of one player, this turn: the nature's
     * base, then the confidence, the purse, the operator's scale and what talk is worth against an
     * emerald, rounded to the nearest whole coin with a half rounded up, and at least one and at
     * most the tariff's most.
     *
     * @param confidence whether something told it in confidence is among what is sold
     * @param market the coins it carries and the turn's tariff, which move the price; open
     */
    static int price(PersonaTraits nature, boolean confidence, Market market) {
        Tariff tariff = Objects.requireNonNull(market.tariff(), "A closed market has no prices.");
        double asked = tariff.base(nature.level(Trait.SHREWDNESS));
        if (nature.level(Trait.GENEROSITY) == Level.VERY_LOW) {
            asked += tariff.tightFistedExtra();
        }
        if (confidence) {
            asked *= tariff.confidenceMultiplier();
        }
        asked *= 1 + tariff.purseStepPercent() / 100 * Math.min(market.coinsCarried(), tariff.purseMaxCoins());
        asked *= tariff.scalePercent() / 100 * tariff.talkPerEmerald();
        double emeralds = Math.floor(Math.min(asked, ONE_HAND_OVER) + 0.5 + HALF_TOLERANCE);
        return (int) Math.max(1, Math.min(Math.floor(tariff.maxPrice()), emeralds));
    }
}
