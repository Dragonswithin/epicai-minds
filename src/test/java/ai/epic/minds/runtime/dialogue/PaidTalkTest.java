package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkReceipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import ai.epic.minds.memory.ConversationRecollection;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Checks {@link PaidTalk} and its place in {@link TurnMemories#select}: what a character keeps
 * back of another player it offers for pay, without a word of the thing itself; that the thing is
 * told only to one who has paid; which natures sell, and which sell a confidence; what stays kept
 * whatever is offered (a nameless traveller's doings, a view kept under a name, anything with
 * sharing off or when the character cannot be paid); how much one payment buys; that a sale in an
 * earlier conversation is known by its receipt, to its buyer alone, so that only what the
 * character has learned since is offered again; and the price, which starts from the nature and
 * moves with the emeralds the character carries, the operator's scale and what Core's economy
 * says talk is worth, and which at Core's shipped settings and base values is, for every nature,
 * purse and scale, what it was before Core set it. Natures are built by hand so each level is
 * exact. Pure values: nothing is recalled from storage, nothing is paid, no Core is read and no
 * model decides anything here.
 */
final class PaidTalkTest {
    private static final UUID ACTOR = UUID.fromString("d77bbb7b-3e1f-48c1-9a9c-1071ea51b882");
    private static final UUID CHARACTER = UUID.fromString("f8e83563-bd9d-46dd-bcd4-09b5965902f7");
    private static final UUID SAM = UUID.fromString("57d8ec5e-4b90-4831-be1e-2f382a125f76");
    private static final UUID ANA = UUID.fromString("00000000-0000-4000-8000-000000000007");
    private static final UUID BEA = UUID.fromString("3c8f6a51-64f3-4f1b-9d0c-7a1d2a4b9e11");
    private static final Instant NOON = Instant.parse("2026-11-13T12:00:00Z");
    private int next;

    @Test
    void whatItKeepsBackOfAPlayerItCanNameIsOfferedAtItsPriceWithoutAWordOfIt() {
        ActorMemoryEntry wool = told(ANA, "Ana told me she sells wool at the well.", "trade", false);
        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        List<ActorMemoryEntry> recalled = List.of(wool, bed, named(ANA, "Ana"));
        PersonaTraits slowToTalk = nature(Map.of(Trait.GOSSIP, Level.LOW));

        TurnMemories free = TurnMemories.select(recalled, SAM, slowToTalk, true);
        assertEquals(List.of(wool), free.hearsay(), "one thing on a subject it likes, as before");
        assertEquals(1, free.withheld(), "and with no way to be paid the rest is simply kept");
        assertEquals(List.of(), termsOnly(free.forPay()));

        TurnMemories payable = select(recalled, slowToTalk, true, Set.of());
        assertEquals(List.of(wool), payable.hearsay());
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 2, java.time.Instant.EPOCH)), termsOnly(payable.forPay()));
        assertEquals(0, payable.withheld(), "what is for pay is not kept to itself");
        assertEquals(List.of(), payable.bought(), "and none of it is in the prompt");
    }

    @Test
    void whatWasPaidForIsToldAndIsNoLongerOffered() {
        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        ActorMemoryEntry debt = told(ANA, "The traveller owes the miller three emeralds.", "personal", false);
        ActorMemoryEntry beas = told(BEA, "Bea told me she is leaving at dawn.", "travel", false);
        List<ActorMemoryEntry> recalled = List.of(bed, debt, beas, named(ANA, "Ana"), named(BEA, "Bea"));
        PersonaTraits noTalker = nature(Map.of(Trait.GOSSIP, Level.LOW, Trait.SHREWDNESS, Level.HIGH));

        TurnMemories paid = select(recalled, noTalker, true, Set.of(ANA));

        assertEquals(List.of("Ana told me she sleeps in the mill loft.", "Ana owes the miller three emeralds."),
                paid.bought().stream().map(ActorMemoryEntry::summary).toList(),
                "told in the words that say who it is about, as hearsay is");
        assertEquals(List.of(new PaidTalk.Offer(BEA, "Bea", 1, 3, java.time.Instant.EPOCH)), termsOnly(paid.forPay()), "the other is still for sale");
        assertEquals(List.of(), paid.hearsay());
        assertEquals(0, paid.withheld());
    }

    @Test
    void aSaleInAnEarlierConversationIsKnownByItsReceiptAndOnlyWhatIsNewIsOfferedAgain() {
        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        ActorMemoryEntry debt = told(ANA, "Ana told me she owes the miller three emeralds.", "personal", false);
        Instant sale = NOON.plusSeconds(600);
        ActorMemoryEntry receipt = receipt(SAM, ANA, "Ana", sale);
        ActorMemoryEntry news = toldAt(ANA, "Ana told me she is leaving at dawn.", "travel", sale.plusSeconds(3_600));
        PersonaTraits noTalker = nature(Map.of(Trait.GOSSIP, Level.LOW, Trait.SHREWDNESS, Level.HIGH));
        List<ActorMemoryEntry> before = List.of(receipt, bed, debt, named(ANA, "Ana"));

        TurnMemories later = select(before, noTalker, true, Set.of());
        assertEquals(List.of(bed, debt), later.bought(), "what was paid for is told again without another payment");
        assertEquals(List.of(), termsOnly(later.forPay()), "and nothing is asked for it");
        assertEquals(0, later.withheld());
        assertEquals(List.of(), later.remembered(), "a receipt is never itself a memory of the buyer");
        assertEquals(List.of(), MemoryRequestHints.knownOf(before, SAM), "nor among what a memory request is told of them");
        assertFalse(later.metBefore(), "and to have paid is not to be known");

        TurnMemories withNews = select(List.of(news, receipt, bed, debt, named(ANA, "Ana")), noTalker, true, Set.of());
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 3, java.time.Instant.EPOCH)), termsOnly(withNews.forPay()),
                "only what it has learned since the sale is for sale");
        assertEquals(List.of(bed, debt), withNews.bought());

        TurnMemories another = TurnMemories.select(before, BEA, noTalker, true, "", false, Optional.empty(), TalkTariffs.plain());
        assertEquals(List.of(), another.bought(), "the receipt is the buyer's alone");
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 2, 3, java.time.Instant.EPOCH)), termsOnly(another.forPay()));
        assertEquals(List.of(), another.hearsay(), "and is never passed on as something known of the buyer");
        assertEquals(0, another.withheld());

        TurnMemories unpayable = TurnMemories.select(before, SAM, noTalker, true, "", false, Optional.empty(), PaidTalk.Market.CLOSED);
        assertEquals(List.of(bed, debt), unpayable.bought(), "what is paid for is told in a turn in which it cannot be paid");
        assertEquals(List.of(), select(before, noTalker, false, Set.of()).bought(), "but not with sharing switched off");

        List<ActorMemoryEntry> ofBea = List.of(receipt(SAM, BEA, "Bea", sale), bed, debt, named(ANA, "Ana"),
                named(BEA, "Bea"));
        assertEquals(List.of(), select(ofBea, noTalker, true, Set.of()).bought(), "a sale about one is no sale about another");
        assertTrue(PaidTalkReceipt.isAbout(receipt, ANA));
        assertFalse(PaidTalkReceipt.isAbout(receipt, BEA));
        assertFalse(PaidTalkReceipt.isAbout(bed, ANA), "only a receipt is a receipt");
    }

    @Test
    void whatWasStoredByTheMomentOfASaleIsPaidForAndWhatCameAfterIsNot() {
        Instant sale = NOON.plusSeconds(60);
        ActorMemoryEntry atTheSale = toldAt(ANA, "Ana told me thing one.", "personal", sale);
        ActorMemoryEntry after = toldAt(ANA, "Ana told me thing two.", "personal", sale.plusNanos(1));
        List<ActorMemoryEntry> older = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            older.add(told(ANA, "Ana told me old thing " + index + ".", "personal", false));
        }
        List<ActorMemoryEntry> keptBack = new ArrayList<>(List.of(after, atTheSale));
        keptBack.addAll(older);

        PaidTalk.Sorted sorted = PaidTalk.sort(nature(Map.of()), keptBack, Map.of(ANA, "Ana"), TalkTariffs.plain(), Map.of(ANA, sale));

        assertEquals(List.of(atTheSale, older.get(0), older.get(1)), sorted.bought(),
                "the newest three of what it knew by then, as one payment bought");
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 2, java.time.Instant.EPOCH)), termsOnly(sorted.offers()));
        assertEquals(2, sorted.kept(), "what lay beyond that payment is still kept");
    }

    @Test
    void aNamelessTravellersDoingsAndAViewKeptUnderANameAreNeverForSale() {
        ActorMemoryEntry nameless = told(ANA, "The traveller told me where the vein of iron lies.", "places", false);
        ActorMemoryEntry repute = new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), "Hilda is said to cheat at the scales.", NOON,
                Optional.of(NameKey.id("Hilda").orElseThrow()), Optional.of(ConversationRecollection.REPUTE), false, java.util.Optional.empty());

        TurnMemories chosen = select(List.of(nameless, repute), nature(Map.of(Trait.GOSSIP, Level.LOW)), true, Set.of());

        assertEquals(List.of(), termsOnly(chosen.forPay()), "a buyer has nobody to ask after");
        assertEquals(2, chosen.withheld());
        assertEquals(List.of(), chosen.bought());
    }

    @Test
    void itsNatureDecidesWhetherItSellsAndWhetherAConfidenceIsAmongWhatItSells() {
        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        ActorMemoryEntry hoard = told(ANA, "Ana told me in confidence where her emeralds are buried.", "personal", true);
        List<ActorMemoryEntry> recalled = List.of(bed, hoard, named(ANA, "Ana"));

        TurnMemories loose = select(recalled, nature(Map.of(Trait.GOSSIP, Level.LOW, Trait.DISCRETION, Level.LOW)),
                true, Set.of());
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 2, 4, java.time.Instant.EPOCH)), termsOnly(loose.forPay()),
                "one that cannot keep a confidence anyway sells it, and at twice the price");

        for (Level keeps : List.of(Level.MIDDLE, Level.HIGH, Level.VERY_HIGH)) {
            PersonaTraits nature = nature(Map.of(Trait.GOSSIP, Level.LOW, Trait.DISCRETION, keeps));
            TurnMemories kept = select(recalled, nature, true, Set.of());
            assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 2, java.time.Instant.EPOCH)), termsOnly(kept.forPay()));
            assertEquals(1, kept.withheld(), "one that keeps confidences keeps them whatever is offered");
            assertEquals(List.of(bed), select(recalled, nature, true, Set.of(ANA)).bought(),
                    "and paying buys only what was for sale");
        }

        for (PersonaTraits unselling : List.of(nature(Map.of(Trait.GOSSIP, Level.VERY_LOW)),
                nature(Map.of(Trait.GOSSIP, Level.LOW, Trait.GENEROSITY, Level.VERY_HIGH)))) {
            TurnMemories kept = select(recalled, unselling, true, Set.of(ANA));
            assertEquals(List.of(), termsOnly(kept.forPay()));
            assertEquals(List.of(), kept.bought(), "one who does not sell tells nothing for a payment either");
            assertEquals(2, kept.withheld());
        }
        assertFalse(PaidTalk.sells(nature(Map.of(Trait.GOSSIP, Level.VERY_LOW))));
        assertTrue(PaidTalk.sells(nature(Map.of())));
    }

    @Test
    void nothingIsForPayWithSharingOffAndALooseTonguedGossipSellsTheConfidenceItDidNotLetSlip() {
        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        ActorMemoryEntry hoard = told(ANA, "Ana told me in confidence where her emeralds are buried.", "personal", true);
        ActorMemoryEntry debt = told(ANA, "Ana told me in confidence that she owes the miller.", "personal", true);
        List<ActorMemoryEntry> recalled = List.of(bed, hoard, debt, named(ANA, "Ana"));

        TurnMemories off = select(recalled, nature(Map.of(Trait.GOSSIP, Level.LOW)), false, Set.of(ANA));
        assertEquals(List.of(), termsOnly(off.forPay()));
        assertEquals(List.of(), off.bought(), "the operator's switch turns selling off with the rest");
        assertEquals(3, off.withheld());

        TurnMemories gossip = select(recalled, nature(Map.of(Trait.GOSSIP, Level.VERY_HIGH, Trait.DISCRETION,
                Level.LOW)), true, Set.of());
        assertEquals(List.of(bed, hoard), gossip.hearsay(), "a gossip gives the plain thing away and lets one slip");
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 4, java.time.Instant.EPOCH)), termsOnly(gossip.forPay()), "and sells the next");

        TurnMemories steady = select(recalled, nature(Map.of(Trait.GOSSIP, Level.VERY_HIGH)), true, Set.of(ANA));
        assertEquals(List.of(bed), steady.hearsay());
        assertEquals(List.of(), termsOnly(steady.forPay()), "a gossip that keeps confidences has nothing left to sell");
        assertEquals(List.of(), steady.bought());
        assertEquals(2, steady.withheld());
    }

    @Test
    void onePaymentBuysTheNewestThreeAndTwoPlayersOfOneNameAreNotBothOffered() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            recalled.add(told(ANA, "Ana told me thing " + index + ".", "personal", false));
        }
        recalled.add(told(BEA, "Bea told me she is leaving at dawn.", "personal", false));
        recalled.add(named(ANA, "Ana"));
        recalled.add(named(BEA, " ana "));
        PersonaTraits nature = nature(Map.of(Trait.GOSSIP, Level.LOW));

        TurnMemories offered = select(recalled, nature, true, Set.of());
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", PaidTalk.MAX_TOLD, 2, java.time.Instant.EPOCH)), termsOnly(offered.forPay()));
        assertEquals(3, offered.withheld(), "two beyond one payment, and the second Ana's one");

        TurnMemories paid = select(recalled, nature, true, Set.of(ANA));
        assertEquals(recalled.subList(0, PaidTalk.MAX_TOLD), paid.bought());
        assertEquals(List.of(new PaidTalk.Offer(BEA, "ana", 1, 2, java.time.Instant.EPOCH)), termsOnly(paid.forPay()),
                "with the first one paid for, the other of that name can be asked after");
    }

    @Test
    void noMoreThanFourPlayersAreOfferedAtOnce() {
        List<ActorMemoryEntry> recalled = new ArrayList<>();
        Map<UUID, String> names = new java.util.HashMap<>();
        for (int index = 0; index < 6; index++) {
            UUID player = new UUID(7, index);
            recalled.add(told(player, "Somebody told me thing " + index + ".", "personal", false));
            names.put(player, "Name" + index);
        }

        PaidTalk.Sorted sorted = PaidTalk.sort(nature(Map.of()), recalled, names, TalkTariffs.plain(), Map.of());

        assertEquals(PaidTalk.MAX_OFFERS, termsOnly(sorted.offers()).size());
        assertEquals(2, sorted.kept());
        assertEquals(new PaidTalk.Sorted(List.of(), List.of(), 6), PaidTalk.sort(nature(Map.of()), recalled, names, PaidTalk.Market.CLOSED, Map.of()), "a character that cannot be paid offers nothing");
    }

    @Test
    void thePriceStartsFromHowHardItBargainsAndHowTightItsFistIs() {
        PaidTalk.Market plain = TalkTariffs.plain();
        assertEquals(1, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.VERY_LOW)), false, plain));
        assertEquals(1, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.LOW)), false, plain));
        assertEquals(2, PaidTalk.price(nature(Map.of()), false, plain));
        assertEquals(3, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.HIGH)), false, plain));
        assertEquals(4, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.VERY_HIGH)), false, plain));
        assertEquals(5, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.VERY_HIGH, Trait.GENEROSITY,
                Level.VERY_LOW)), false, plain));
        assertEquals(10, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.VERY_HIGH, Trait.GENEROSITY,
                Level.VERY_LOW)), true, plain), "a confidence costs twice as much");
    }

    @Test
    void thePriceMovesWithTheEmeraldsItCarriesAndTheOperatorsScale() {
        PersonaTraits ordinary = nature(Map.of());
        assertEquals(2, PaidTalk.price(ordinary, false, TalkTariffs.market(3, 100)), "a few coins change nothing");
        assertEquals(3, PaidTalk.price(ordinary, false, TalkTariffs.market(8, 100)),
                "half as much again for every eight it carries");
        assertEquals(4, PaidTalk.price(ordinary, false, TalkTariffs.market(16, 100)));
        assertEquals(6, PaidTalk.price(ordinary, false, TalkTariffs.market(32, 100)));
        assertEquals(10, PaidTalk.price(ordinary, false, TalkTariffs.market(64, 100)));
        assertEquals(10, PaidTalk.price(ordinary, false, TalkTariffs.market(2_304, 100)),
                "a full purse asks five times the plain price and no more");
        assertEquals(1, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.LOW)), false,
                TalkTariffs.market(7, 100)), "one who asks a single emerald asks two from eight coins on");
        assertEquals(2, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.LOW)), false,
                TalkTariffs.market(8, 100)));

        assertEquals(8, PaidTalk.price(ordinary, false, TalkTariffs.market(0, 400)),
                "where emeralds are cheap the operator scales every price");
        assertEquals(1, PaidTalk.price(ordinary, false, TalkTariffs.market(0, 25)), "never less than one");
        assertEquals(64, PaidTalk.price(nature(Map.of(Trait.SHREWDNESS, Level.VERY_HIGH,
                Trait.GENEROSITY, Level.VERY_LOW)), true, TalkTariffs.market(64, 1_600)), "nor more than a stack");
        assertThrows(IllegalArgumentException.class, () -> TalkTariffs.market(-1, 100));
        assertThrows(IllegalArgumentException.class, () -> TalkTariffs.market(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new PaidTalk.Market(true, 0, null),
                "an open market has prices");
        assertThrows(IllegalArgumentException.class, () -> new PaidTalk.Market(false, 0, TalkTariffs.shipped()));

        ActorMemoryEntry bed = told(ANA, "Ana told me she sleeps in the mill loft.", "personal", false);
        TurnMemories rich = TurnMemories.select(List.of(bed, named(ANA, "Ana")), SAM, nature(Map.of(Trait.GOSSIP, Level.LOW)), true, "", false, Optional.empty(), TalkTariffs.market(16, 200));
        assertEquals(List.of(new PaidTalk.Offer(ANA, "Ana", 1, 8, java.time.Instant.EPOCH)), termsOnly(rich.forPay()),
                "the price a prompt names is this turn's, purse and scale included");
    }

    @Test
    void oneWhoseNatureSellsNothingIsMarkedAsTakingNoPayWhileItKeepsSomebodyBack() {
        List<ActorMemoryEntry> recalled = List.of(told(ANA, "Ana told me she sleeps in the mill loft.", "personal",
                false), named(ANA, "Ana"));
        PersonaTraits closeMouthed = nature(Map.of(Trait.GOSSIP, Level.VERY_LOW));

        TurnMemories silent = select(recalled, closeMouthed, true, Set.of());
        assertTrue(silent.takesNoPay());
        assertEquals(List.of(), termsOnly(silent.forPay()));
        assertFalse(select(recalled, nature(Map.of(Trait.GOSSIP, Level.LOW)), true, Set.of()).takesNoPay(),
                "one that would sell is not marked");
        assertFalse(select(recalled, closeMouthed, false, Set.of()).takesNoPay(), "with sharing off nothing is said");
        assertFalse(select(List.of(), closeMouthed, true, Set.of()).takesNoPay(), "nor while it keeps nobody back");
        assertThrows(IllegalArgumentException.class, () -> new TurnMemories(List.of(), List.of(), false, 0,
                Optional.empty(), false, 0, TurnMemories.Names.NONE, Optional.empty(),
                List.of(new PaidTalk.Offer(ANA, "Ana", 1, 2, java.time.Instant.EPOCH)), List.of(), List.of(), true));
    }

    @Test
    void atCoresShippedSettingsAndBaseValuesEveryPriceIsWhatItWasBeforeCoreSetIt() {
        int compared = 0;
        for (Level shrewdness : Level.values()) {
            for (Level generosity : List.of(Level.VERY_LOW, Level.MIDDLE, Level.VERY_HIGH)) {
                PersonaTraits nature = nature(Map.of(Trait.SHREWDNESS, shrewdness, Trait.GENEROSITY, generosity));
                for (boolean confidence : new boolean[]{false, true}) {
                    for (int coins = 0; coins <= 80; coins++) {
                        for (int percent : new int[]{25, 50, 100, 150, 400, 1_600}) {
                            assertEquals(priceBeforeCore(nature, confidence, coins, percent),
                                    PaidTalk.price(nature, confidence, TalkTariffs.market(coins, percent)),
                                    shrewdness + "/" + generosity + "/" + confidence + "/" + coins + "/" + percent);
                            compared++;
                        }
                    }
                }
            }
        }
        assertEquals(5 * 3 * 2 * 81 * 6, compared);
    }

    @Test
    void thePriceFollowsWhatCoreSaysTalkIsWorthAndItsOwnLimit() {
        PersonaTraits ordinary = nature(Map.of());
        PaidTalk.Tariff shipped = TalkTariffs.shipped();
        assertEquals(4, PaidTalk.price(ordinary, false, new PaidTalk.Market(true, 0, withWorth(shipped, 2.0))),
                "where talk has come to be worth twice an emerald, twice the emeralds");
        assertEquals(1, PaidTalk.price(ordinary, false, new PaidTalk.Market(true, 0, withWorth(shipped, 0.5))),
                "and where an emerald has come to be worth twice as much, half");
        assertEquals(2, PaidTalk.price(ordinary, false, new PaidTalk.Market(true, 0, withWorth(shipped, 0.75))),
                "one and a half rounds up");
        PaidTalk.Tariff capped = new PaidTalk.Tariff(shipped.baseByShrewdness(), 1, 2, 6.25, 64, 5, 100, 1);
        assertEquals(5, PaidTalk.price(ordinary, false, new PaidTalk.Market(true, 64, capped)),
                "never over the most Core allows");
        assertThrows(IllegalArgumentException.class,
                () -> new PaidTalk.Tariff(shipped.baseByShrewdness(), 1, 2, 6.25, 64, 65, 100, 1),
                "and never over one hand-over");
        assertThrows(IllegalArgumentException.class,
                () -> new PaidTalk.Tariff(Map.of(Level.MIDDLE, 2.0), 1, 2, 6.25, 64, 64, 100, 1),
                "a base for every level");
        assertThrows(IllegalArgumentException.class,
                () -> new PaidTalk.Tariff(shipped.baseByShrewdness(), 1, 2, 6.25, 64, 64, 100, Double.NaN));
    }

    @Test
    void confidenceMultiplierPrecedesRoundingAndTheConfiguredCap() {
        PersonaTraits ordinary = nature(Map.of());
        PaidTalk.Tariff shipped = TalkTariffs.shipped();
        PaidTalk.Market purse = new PaidTalk.Market(true, 4, shipped);
        assertEquals(3, PaidTalk.price(ordinary, false, purse), "2.5 rounds up");
        assertEquals(5, PaidTalk.price(ordinary, true, purse), "twice the unrounded 2.5, not twice 3");
        PaidTalk.Tariff custom = new PaidTalk.Tariff(shipped.baseByShrewdness(), 1, 1.5, 6.25, 64, 64, 100, 1);
        assertEquals(4, PaidTalk.price(ordinary, true, new PaidTalk.Market(true, 4, custom)),
                "configured 1.5 multiplier makes 3.75, rounded to 4");
        PaidTalk.Tariff capped = new PaidTalk.Tariff(shipped.baseByShrewdness(), 1, 3, 6.25, 64, 4, 100, 1);
        assertEquals(4, PaidTalk.price(ordinary, true, new PaidTalk.Market(true, 4, capped)),
                "the configured cap still bounds the multiplied price");
    }

    private static PaidTalk.Tariff withWorth(PaidTalk.Tariff tariff, double talkPerEmerald) {
        return new PaidTalk.Tariff(tariff.baseByShrewdness(), tariff.tightFistedExtra(), tariff.confidenceMultiplier(),
                tariff.purseStepPercent(), tariff.purseMaxCoins(), tariff.maxPrice(), tariff.scalePercent(),
                talkPerEmerald);
    }

    /** The price as this plugin worked it out before Core set its numbers, kept to compare against. */
    private static int priceBeforeCore(PersonaTraits nature, boolean confidence, int coinsCarried, int pricePercent) {
        int byNature = switch (nature.level(Trait.SHREWDNESS)) {
            case VERY_LOW, LOW -> 1;
            case MIDDLE -> 2;
            case HIGH -> 3;
            case VERY_HIGH -> 4;
        };
        if (nature.level(Trait.GENEROSITY) == Level.VERY_LOW) {
            byNature++;
        }
        if (confidence) {
            byNature *= 2;
        }
        long sixteenths = (long) byNature * (16 + Math.min(coinsCarried, 64));
        long emeralds = (sixteenths * pricePercent + 800) / 1_600;
        return (int) Math.max(1, Math.min(64, emeralds));
    }

    private static List<PaidTalk.Offer> termsOnly(List<PaidTalk.Offer> offers) {
        return offers.stream().map(offer -> new PaidTalk.Offer(offer.about(),offer.name(),offer.things(),offer.emeralds(),Instant.EPOCH)).toList();
    }

    private static TurnMemories select(List<ActorMemoryEntry> recalled, PersonaTraits nature, boolean sharing,
                                       Set<UUID> paidFor) {
        var withReceipts = new ArrayList<ActorMemoryEntry>(recalled);
        for (UUID about : paidFor) { withReceipts.add(receipt(SAM, about, "Known", NOON.plusSeconds(600))); }
        return TurnMemories.select(withReceipts, SAM, nature, sharing, "", false, Optional.empty(), TalkTariffs.plain());
    }

    /** A nature in the middle of every scale but those given, that likes to talk about prices and animals. */
    private static PersonaTraits nature(Map<Trait, Level> marked) {
        EnumMap<Trait, Level> levels = new EnumMap<>(Trait.class);
        for (Trait trait : Trait.values()) {
            levels.put(trait, Level.MIDDLE);
        }
        levels.putAll(marked);
        return new PersonaTraits(levels, "wry", List.of("prices and a good bargain", "animals"));
    }

    private ActorMemoryEntry told(UUID player, String text, String topic, boolean confidential) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), text, NOON, Optional.of(player),
                Optional.of(topic), confidential, java.util.Optional.empty());
    }

    private ActorMemoryEntry toldAt(UUID player, String text, String topic, Instant when) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, new ActorMemorySource(new UUID(9, next++),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, when), text, when, Optional.of(player),
                Optional.of(topic), false, java.util.Optional.empty());
    }

    /** The receipt of a telling about one player sold to another, as the memory writer stores one. */
    private static ActorMemoryEntry receipt(UUID buyer, UUID about, String name, Instant when) {
        return new ActorMemoryEntry(ACTOR, CHARACTER, PaidTalkReceipt.source(CHARACTER, buyer, about, when), name, when,
                Optional.of(buyer), Optional.of(PaidTalkReceipt.TOPIC), false, java.util.Optional.empty());
    }

    /** The name a player gave the character, as the memory writer stores one. */
    private ActorMemoryEntry named(UUID player, String name) {
        return told(player, name, ConversationRecollection.NAME, false);
    }
}
