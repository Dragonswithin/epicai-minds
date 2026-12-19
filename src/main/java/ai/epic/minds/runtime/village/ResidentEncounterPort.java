package ai.epic.minds.runtime.village;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * What EpicAI-Minds needs to know of two residents that have stopped to talk, with no Villagers
 * type in it.
 *
 * <p>When two residents meet is behavior, and Villagers' to decide and carry out: it starts an
 * encounter by its own policy, holds both residents itself and ends it when it will. Minds only
 * reads the encounters there are and, for one it means to put words to, asks that it last long
 * enough to be heard. It starts none and holds no resident for one. A bargain between two
 * residents is likewise Villagers' to decide, by its own rule and with no model: an encounter of
 * {@link Cause#TRADE} carries how that bargain ended ({@link Deal}), and Minds only puts words to
 * it. The adapter over the Villagers
 * API registers this as a Bukkit service where that API offers encounters; without it residents
 * do not talk with each other. Every method is called on the server thread.
 */
public interface ResidentEncounterPort {
    /** The original owner-issued participant token, bound to one player and exact resident pair. */
    record Join(UUID id, UUID player, UUID encounter, UUID firstActor, UUID firstCharacter, UUID secondActor, UUID secondCharacter) {
        public boolean matches(UUID expectedPlayer, Encounter original) {
            return player.equals(expectedPlayer) && encounter.equals(original.id()) && firstActor.equals(original.firstActor())
                    && firstCharacter.equals(original.firstCharacter()) && secondActor.equals(original.secondActor())
                    && secondCharacter.equals(original.secondCharacter());
        }
    }

    /** Optional Villagers 6.5 server-thread authority for participation without replacing either original hold. */
    interface Participation {
        /** Adds this player to an existing social encounter only on explicit input. */
        Optional<Join> join(Encounter encounter, UUID clickedActor, UUID player, int ticks);

        /** Reads the original membership, or renews only that token when ticks is positive. */
        boolean joined(Join original, int ticks);

        /** Removes only the supplied player's token, leaving the two residents' own holds with Villagers. */
        void leave(Join original);
    }

    /** Why the two stopped, as the owner of the encounter reports it. */
    enum Cause {
        /** They met while each was about its own business. */
        PASSING,
        /** They are at a place where the village gathers, such as its well. */
        AT_FEATURE,
        /** One is handing the other something it needed. */
        HAND_OVER,
        /** One came to buy something from the other, and the two have bargained ({@link Encounter#deal}). */
        TRADE
    }

    /**
     * So many of one kind of thing.
     *
     * @param thing the kind in plain words, such as {@code oak log}
     * @param count how many, at least 1
     */
    record Goods(String thing, int count) {
        public Goods {
            if (Objects.requireNonNull(thing, "thing").isBlank() || count < 1) {
                throw new IllegalArgumentException("Goods are at least one of a named thing.");
            }
        }
    }

    /**
     * How a bargain between the two ended. Only an ended one is reported: struck, with the goods
     * moved, or one the two could not agree on. A price is counted in the kind of thing the buyer
     * pays in.
     *
     * @param buyer the character that came to buy
     * @param seller the character it came to
     * @param wanted what the buyer came for
     * @param payment what the buyer paid when the bargain was struck; otherwise the most it would
     *     or could give, or empty when that was nothing at all
     * @param struck whether the goods changed hands
     * @param couldNotSpare for a bargain not struck, whether the buyer would have paid the seller's
     *     price and could not spare so many; false when it would not pay it
     * @param sellerFloor the least the seller would take, at least 1
     * @param buyerCeiling the most the buyer would give, at least 0
     * @param rounds how hard the bargaining was, from 1, settled at once, to 4
     */
    record Deal(UUID buyer, UUID seller, Goods wanted, Optional<Goods> payment, boolean struck, boolean couldNotSpare,
                int sellerFloor, int buyerCeiling, int rounds) {
        public Deal {
            Objects.requireNonNull(buyer, "buyer");
            Objects.requireNonNull(seller, "seller");
            Objects.requireNonNull(wanted, "wanted");
            Objects.requireNonNull(payment, "payment");
            if (buyer.equals(seller) || sellerFloor < 1 || buyerCeiling < 0 || rounds < 1 || rounds > 4) {
                throw new IllegalArgumentException("A bargain has two parties, a floor of at least 1, a ceiling of "
                        + "at least 0 and 1 to 4 rounds.");
            }
            if (struck && (payment.isEmpty() || couldNotSpare)) {
                throw new IllegalArgumentException("A bargain that was struck was paid for.");
            }
        }
    }

    /**
     * Two residents stopped together.
     *
     * @param id the encounter, stable for as long as it lasts
     * @param firstActor the first resident's Core actor
     * @param firstCharacter that resident's character identity
     * @param secondActor the second resident's Core actor
     * @param secondCharacter that resident's character identity
     * @param cause why they stopped
     * @param ticksLeft server ticks until the encounter ends unless it is extended, at least 0
     * @param deal how their bargain ended, for an encounter of {@link Cause#TRADE} and for no other
     */
    record Encounter(UUID id, UUID firstActor, UUID firstCharacter, UUID secondActor, UUID secondCharacter, Cause cause,
                     int ticksLeft, Optional<Deal> deal) {
        public Encounter {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(firstActor, "firstActor");
            Objects.requireNonNull(firstCharacter, "firstCharacter");
            Objects.requireNonNull(secondActor, "secondActor");
            Objects.requireNonNull(secondCharacter, "secondCharacter");
            Objects.requireNonNull(cause, "cause");
            Objects.requireNonNull(deal, "deal");
            if (ticksLeft < 0) {
                throw new IllegalArgumentException("An encounter cannot have less than no time left.");
            }
            if ((cause == Cause.TRADE) != deal.isPresent()) {
                throw new IllegalArgumentException("A trade carries its bargain, and no other encounter has one.");
            }
            deal.ifPresent(ended -> {
                boolean theTwo = ended.buyer().equals(firstCharacter) && ended.seller().equals(secondCharacter)
                        || ended.buyer().equals(secondCharacter) && ended.seller().equals(firstCharacter);
                if (!theTwo) {
                    throw new IllegalArgumentException("A bargain is between the two who stopped.");
                }
            });
        }

        /** An encounter that is no trade. */
        public Encounter(UUID id, UUID firstActor, UUID firstCharacter, UUID secondActor, UUID secondCharacter,
                         Cause cause, int ticksLeft) {
            this(id, firstActor, firstCharacter, secondActor, secondCharacter, cause, ticksLeft, Optional.empty());
        }
    }

    /**
     * The encounters under way now; empty when there are none or they cannot be read. A trade is
     * among them only once its bargain has ended, and one whose owner gives an occasion this
     * plugin has no words for is not.
     */
    List<Encounter> current();

    /**
     * Asks that an encounter last at least this many ticks from now. Its owner may grant less.
     *
     * @return the ticks the encounter now has left, or empty when it has ended or the request was refused
     */
    OptionalInt extend(UUID encounterId, int ticks);
}
