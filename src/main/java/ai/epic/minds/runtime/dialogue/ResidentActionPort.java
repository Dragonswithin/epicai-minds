package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * How a conversation asks the owner of a resident's behavior to have it act for the player.
 *
 * <p>EpicAI-Minds never moves a resident or its items. The character decides to ask, this port
 * carries the asking, and its implementer (Villagers, through {@code VillagerResidentActions})
 * judges every request against its own policy and carries out what it accepts. A price is the
 * behavior owner's as well: {@link #prices} reads what a resident sells and buys and for how much,
 * and {@link #quote} has an exchange judged before the player is asked to agree to it, so the
 * character bargains from the owner's figures and never from a model's guess; {@link #storePrices}
 * and {@link #storeQuote} do the same for goods its village's store can spare and the resident sells
 * on the village's behalf, and {@link #craftOffer} and {@link #craftQuote} for what a crafter makes
 * to a player's order, and {@link #hireOffer} and {@link #hireQuote} for hiring a resident as a guard
 * or a porter for some minutes; {@link #plantQuote} judges a planting where the player is looking, and
 * {@link #placeQuote} a placing of the player's own blocks there. The port's values
 * hold no Villagers or Core type, so the dialogue owners and their tests stand without either.
 *
 * <p>Every method is called on the server thread and must not block. An implementer that cannot
 * answer returns an empty or refused value rather than throwing. Codes are the behavior owner's
 * stable lowercase codes, kept for logs and for {@link ActionMenu} to put into plain words.
 */
public interface ResidentActionPort {
    /** A live grant to offer opening this giver's window for this exact character. Opening moves no items. */
    default boolean giftAvailable(UUID actor, UUID character, UUID player) {
        return false;
    }

    /**
     * Starts one native gift-window open on the server thread. Its stage carries the actual session
     * UUID once open, or empty on refusal. Exceptional completion leaves the outcome unconfirmed.
     * Completion may occur off the server thread. No acceptance of goods is implied.
     */
    default CompletionStage<Optional<UUID>> openGift(UUID actor, UUID character, UUID player) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /** Resolves the current owner and invokes it just once, including when its reply is lost. */
    static CompletionStage<Optional<UUID>> requestGiftWindow(Supplier<Optional<ResidentActionPort>> owners,
                                                               UUID actor, UUID character, UUID player) {
        try {
            Optional<ResidentActionPort> owner = owners.get();
            if (owner.isEmpty()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return Objects.requireNonNull(owner.orElseThrow().openGift(actor, character, player), "gift window stage");
        } catch (RuntimeException | LinkageError unavailable) {
            return CompletableFuture.failedFuture(unavailable);
        }
    }

    /**
     * Opens one judged carried-inventory or village Store recipe for its original parties and source. SUCCESS means only
     * that the physical merchant window opened. Only the player's native result take may
     * settle an exchange. An unavailable owner supplies no window.
     */
    default CompletionStage<Optional<UUID>> openMerchant(Ask ask) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /** The things a resident can be asked to do. Each lowercase name is also the reply's action word. */
    enum Kind {
        FOLLOW, STAY, COME_HERE, GO_TO, LEAD, GIVE, TAKE, TRADE, FIGHT, DEFEND,
        /** Fetch goods the village's store can spare and sell them to the player (Villagers API 3.4). */
        SELL_FROM_STORE,
        /** Make one kind of item to the player's order and sell it to them (Villagers API 3.5). */
        CRAFT_TO_ORDER,
        /** Be hired for some minutes, as a guard or a porter, and paid up front (Villagers API 3.6). */
        HIRE,
        /** Plant one sapling or seed where the player is looking, theirs or the store's (Villagers API 3.7). */
        PLANT,
        /**
         * Place the player's own blocks, one kind and at most eight, from where the
         * player was looking (Villagers API 3.9, its {@code PLACE}); its word is {@code place_blocks}, apart
         * from a reply's {@code place} field.
         */
        PLACE_BLOCKS;

        /** The action word a reply uses for this kind. */
        public String word() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** Whether the resident takes items from the player, which needs the player's explicit consent. */
        public boolean takesFromPlayer() {
            return this == TAKE || this == TRADE || this == SELL_FROM_STORE || this == CRAFT_TO_ORDER || this == HIRE
                    || this == PLANT || this == PLACE_BLOCKS;
        }
    }

    /** Some of one item, named by its namespaced key, such as {@code minecraft:bread}. */
    record Stack(String itemKey, int count) {
        public Stack {
            Objects.requireNonNull(itemKey, "itemKey");
            if (!itemKey.matches("[a-z0-9_.-]+:[a-z0-9_/.-]+") || count < 1) {
                throw new IllegalArgumentException("A stack is a namespaced item key and a positive count.");
            }
        }
    }

    /** A request the resident is carrying out now. {@code ours} is false for another plugin's. */
    record Running(UUID requestId, Kind kind, boolean ours) {
        public Running {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(kind, "kind");
        }
    }

    /**
     * What may be asked of a resident for a player now.
     *
     * @param available the kinds a request would be accepted for, arguments aside
     * @param unavailable every other kind, with the code a request for it would be refused with
     * @param places the plain labels a {@link Kind#GO_TO} or {@link Kind#LEAD} may name, such as {@code home}
     * @param running the resident's live request, whoever holds it
     * @param carriedMerchant whether this owner can open a native carried-goods trade for these parties
     * @param storeMerchant whether these parties may trade the village Store's goods through a native window
     */
    record Offer(Set<Kind> available, Map<Kind, String> unavailable, List<String> places, Optional<Running> running,
                 boolean carriedMerchant, boolean storeMerchant) {
        /** A carried-goods merchant grants no access to the village's stock. */
        public Offer(Set<Kind> available, Map<Kind, String> unavailable, List<String> places, Optional<Running> running,
                     boolean carriedMerchant) {
            this(available, unavailable, places, running, carriedMerchant, false);
        }

        /** Read-only prices remain available on owners without a native merchant. */
        public Offer(Set<Kind> available, Map<Kind, String> unavailable, List<String> places, Optional<Running> running) {
            this(available, unavailable, places, running, false);
        }

        public Offer {
            available = Set.copyOf(available);
            unavailable = Map.copyOf(unavailable);
            places = List.copyOf(places);
            Objects.requireNonNull(running, "running");
        }
    }

    /**
     * One request for a resident to act for a player.
     *
     * @param place the offered label a {@link Kind#GO_TO} or {@link Kind#LEAD} names; for a
     *     {@link Kind#HIRE}, the work, {@code guard} or {@code porter}
     * @param target the entity a {@link Kind#FIGHT} is sent at
     * @param residentGives what the resident hands the player (give, trade; for sell_from_store, what
     *     it fetches from the village's store; for craft_to_order, the one kind of item it makes; for
     *     plant, the one sapling or seed it plants)
     * @param playerGives what the player hands the resident (take, trade)
     * @param minutes for a {@link Kind#HIRE}, how long it is hired for; 0 for every other kind
     */
    record Ask(UUID actorId, UUID characterId, UUID playerId, Kind kind, Optional<String> place, Optional<UUID> target,
               List<Stack> residentGives, List<Stack> playerGives, int minutes) {
        /** A request that is not a hire. */
        public Ask(UUID actorId, UUID characterId, UUID playerId, Kind kind, Optional<String> place,
                   Optional<UUID> target, List<Stack> residentGives, List<Stack> playerGives) {
            this(actorId, characterId, playerId, kind, place, target, residentGives, playerGives, 0);
        }

        public Ask {
            if (minutes < 0) {
                throw new IllegalArgumentException("A hire is for no less than no time.");
            }
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(characterId, "characterId");
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(place, "place");
            Objects.requireNonNull(target, "target");
            residentGives = List.copyOf(residentGives);
            playerGives = List.copyOf(playerGives);
        }

    }

    /** The answer to an {@link Ask}: accepted with its request id, or refused with a code. */
    record Answer(Optional<UUID> requestId, String code) {
        public Answer {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(code, "code");
        }

        public static Answer accepted(UUID requestId, String code) {
            return new Answer(Optional.of(requestId), code);
        }

        public static Answer refused(String code) {
            return new Answer(Optional.empty(), code);
        }

        public boolean accepted() {
            return requestId.isPresent();
        }
    }

    /** Where an accepted request stands: still live, or ended well or badly, with its code. */
    record Progress(boolean ended, boolean succeeded, String code) {
        public Progress {
            Objects.requireNonNull(code, "code");
        }
    }

    /** The real owner's immutable approval, not permission minted by this consumer or a model. */
    record ApprovalOffer(UUID id, Ask ask, Instant expiresAt) {
        public ApprovalOffer { Objects.requireNonNull(id); Objects.requireNonNull(ask); Objects.requireNonNull(expiresAt); }
    }
    /** A directed drop is available only when the owner actually prepared that route for this original offer. */
    record PreparedApproval(Optional<ApprovalOffer> offer, String code, boolean acceptsGroundGift) {
        public PreparedApproval {
            Objects.requireNonNull(offer); Objects.requireNonNull(code);
            if (acceptsGroundGift && offer.isEmpty()) { throw new IllegalArgumentException("A ground gift needs an original offer."); }
        }
        public PreparedApproval(Optional<ApprovalOffer> offer, String code) { this(offer, code, false); }
        public static PreparedApproval refused(String code) { return new PreparedApproval(Optional.empty(), code); }
    }
    enum ApprovalState { OFFERED, SUBMITTED, DECLINED, EXPIRED, REFUSED, REVIEW_REQUIRED }
    /** REVIEW dominates last-known request/progress; submitted is not payment or physical completion. */
    record Approval(UUID offerId, ApprovalState state, Optional<UUID> requestId, Optional<Progress> progress,
                    boolean paymentCompleted, boolean groundGiftCompleted, String code) {
        public Approval(UUID offerId, ApprovalState state, Optional<UUID> requestId, Optional<Progress> progress,
                        boolean paymentCompleted, String code) {
            this(offerId, state, requestId, progress, paymentCompleted, false, code);
        }

        public Approval {
            Objects.requireNonNull(offerId); Objects.requireNonNull(state); Objects.requireNonNull(requestId);
            Objects.requireNonNull(progress); Objects.requireNonNull(code);
            if (groundGiftCompleted && (paymentCompleted || state != ApprovalState.SUBMITTED || requestId.isEmpty()
                    || progress.filter(value -> value.ended() && value.succeeded() && value.code().equals("ground_gift_received")).isEmpty())) {
                throw new IllegalArgumentException("Ground gift requires its own completed physical pickup.");
            }
            if (paymentCompleted && (state != ApprovalState.SUBMITTED || requestId.isEmpty()
                    || progress.filter(value -> value.ended() && value.succeeded()).isEmpty())) {
                throw new IllegalArgumentException("Only an actual original completed take can prove a paid telling.");
            }
        }
    }

    /**
     * One line of a resident's price list: {@code items} of a thing for {@code currency} of the
     * currency, the smallest whole pair the resident deals at, so one of the two is 1.
     *
     * @param itemKey the thing's namespaced key
     * @param items how many of it
     * @param currency how many of the currency
     * @param available for a thing it sells, how many it can spare; for a thing it buys, how many
     *     it still wishes for
     */
    record Terms(String itemKey, int items, int currency, int available) {
        public Terms {
            Objects.requireNonNull(itemKey, "itemKey");
            if (items < 1 || currency < 1 || available < 0) {
                throw new IllegalArgumentException("A price is at least one thing for at least one of the currency.");
            }
        }
    }

    /**
     * What a resident sells and buys now, at prices its owner worked out from what it carries,
     * what it wishes for and how hard it bargains.
     *
     * @param currencyKey the thing the prices are counted in
     * @param currencyCarried how many of it the resident carries, which is all it can pay
     * @param sells what it can spare, and what it asks for it
     * @param buys what it wishes for, and what it would pay
     */
    record Prices(String currencyKey, int currencyCarried, List<Terms> sells, List<Terms> buys) {
        public Prices {
            Objects.requireNonNull(currencyKey, "currencyKey");
            sells = List.copyOf(sells);
            buys = List.copyOf(buys);
            if (currencyCarried < 0) {
                throw new IllegalArgumentException("Nobody carries less than nothing.");
            }
        }
    }

    /**
     * The behavior owner's judgement of one proposed exchange, before anyone is asked to agree.
     *
     * @param acceptable whether the resident would make it
     * @param refusal the owner's code when it would not, such as {@code price_too_low}; empty otherwise
     * @param playerGivesInstead for a price that was too low, what the player would have to hand
     *     over for what the resident named; empty when the owner gives no such counter
     * @param residentGivesInstead for a price that was too low, the most of what the resident
     *     named that the player's offer pays for; empty when it pays for none of it
     * @param hungryForFood the owner values food the resident would receive above its worth just
     *     now, because the resident is starving (Villagers API 3.11, its {@code STARVING} basis;
     *     a starving villager values food over emeralds)
     */
    record Quote(boolean acceptable, String refusal, List<Stack> playerGivesInstead, List<Stack> residentGivesInstead,
                 boolean hungryForFood) {
        /** A judgement with no hunger in it. */
        public Quote(boolean acceptable, String refusal, List<Stack> playerGivesInstead,
                     List<Stack> residentGivesInstead) {
            this(acceptable, refusal, playerGivesInstead, residentGivesInstead, false);
        }

        public Quote {
            Objects.requireNonNull(refusal, "refusal");
            playerGivesInstead = List.copyOf(playerGivesInstead);
            residentGivesInstead = List.copyOf(residentGivesInstead);
        }
    }

    /**
     * One thing a crafter makes to order: {@code items} of it for {@code currency} of the currency,
     * the materials one such lot takes, and about how long it takes.
     *
     * @param available how many lots the crafter's and its village's spare materials cover
     * @param bill the materials for one lot; a player who hands any of them over pays less
     * @param estimatedTicks about how many server ticks one order takes, materials fetched and made
     */
    record CraftTerms(String itemKey, int items, int currency, int available, List<Stack> bill, int estimatedTicks) {
        public CraftTerms {
            Objects.requireNonNull(itemKey, "itemKey");
            bill = List.copyOf(bill);
            if (items < 1 || currency < 1 || available < 0 || estimatedTicks < 0) {
                throw new IllegalArgumentException("A made thing is at least one for at least one of the currency.");
            }
        }
    }

    /**
     * What a crafter makes to order now, or why it makes nothing.
     *
     * @param currencyKey the thing the prices are counted in
     * @param makes what it can make, each with its price and bill
     * @param unavailable the owner's code when it makes nothing now, such as {@code village_needs_first}
     */
    record CraftOffer(String currencyKey, List<CraftTerms> makes, Optional<String> unavailable) {
        public CraftOffer {
            Objects.requireNonNull(currencyKey, "currencyKey");
            makes = List.copyOf(makes);
            Objects.requireNonNull(unavailable, "unavailable");
        }
    }

    /**
     * One kind of work a resident may be hired for: {@code minutes} of it for {@code currency} of the
     * currency.
     *
     * @param work {@code guard} or {@code porter}
     */
    record HireTerms(String work, int minutes, int currency) {
        public HireTerms {
            Objects.requireNonNull(work, "work");
            if (minutes < 1 || currency < 1) {
                throw new IllegalArgumentException("A wage is at least one minute for at least one of the currency.");
            }
        }
    }

    /**
     * What a resident may be hired for now.
     *
     * @param works each work it may be hired for, with its wage
     * @param unavailable each other work, with the owner's code, such as {@code not_armed}
     * @param maxMinutes the longest hire on offer now
     */
    record HireOffer(String currencyKey, List<HireTerms> works, Map<String, String> unavailable, int maxMinutes) {
        public HireOffer {
            Objects.requireNonNull(currencyKey, "currencyKey");
            works = List.copyOf(works);
            unavailable = Map.copyOf(unavailable);
            if (maxMinutes < 0) {
                throw new IllegalArgumentException("No hire is shorter than no time.");
            }
        }
    }

    /** What may be asked now, or empty when the behavior owner cannot say. */
    Optional<Offer> offer(UUID actorId, UUID playerId);

    /** Submits one request; the answer is immediate and the work follows. */
    Answer submit(Ask ask);

    PreparedApproval prepareApproval(Ask ask);

    /** Creates a free one-way gift. Earlier owners keep their inventory-only approval behavior. */
    default PreparedApproval prepareGiftApproval(Ask ask) { return prepareApproval(ask); }
    /** Removes an unclaimed physical-drop option when its private offer leaves the frontend. */
    default void withdrawGiftApproval(ApprovalOffer offer) { }

    Optional<Approval> decideApproval(ApprovalOffer offer, UUID currentPlayerId, boolean agreed);
    Optional<Approval> approval(ApprovalOffer offer);

    /** How a request this port accepted is going, or empty once it is forgotten or unreadable. */
    Optional<Progress> progress(UUID requestId);

    /** Ends a request this port accepted; one that has already ended is left alone. */
    void cancel(UUID requestId);

    /**
     * What the resident sells and buys for this player now. Empty when the behavior owner keeps no
     * prices or cannot say; the resident then trades as it did before prices, and the owner still
     * judges every exchange when it is submitted.
     */
    default Optional<Prices> prices(UUID actorId, UUID playerId) {
        return Optional.empty();
    }

    /**
     * The behavior owner's judgement of an exchange nobody has agreed to yet. Empty when it gives
     * none; the exchange is then judged only when it is submitted.
     */
    default Optional<Quote> quote(UUID actorId, UUID playerId, List<Stack> residentGives, List<Stack> playerGives) {
        return Optional.empty();
    }

    /**
     * What the village's store can spare for this player through this resident now, at the behavior
     * owner's prices; {@link Prices#buys} is empty. Empty when the owner keeps no store or cannot say.
     */
    default Optional<Prices> storePrices(UUID actorId, UUID playerId) {
        return Optional.empty();
    }

    /** The behavior owner's judgement of a sale from the store nobody has agreed to yet; empty when it gives none. */
    default Optional<Quote> storeQuote(UUID actorId, UUID playerId, List<Stack> storeGives, List<Stack> playerGives) {
        return Optional.empty();
    }

    /** What this resident makes to order for this player now; empty when its owner has no crafting or cannot say. */
    default Optional<CraftOffer> craftOffer(UUID actorId, UUID playerId) {
        return Optional.empty();
    }

    /** The behavior owner's judgement of an order nobody has agreed to yet; empty when it gives none. */
    default Optional<Quote> craftQuote(UUID actorId, UUID playerId, Stack made, List<Stack> playerGives) {
        return Optional.empty();
    }

    /** What this resident may be hired for now; empty when its owner has no hiring or cannot say. */
    default Optional<HireOffer> hireOffer(UUID actorId, UUID playerId) {
        return Optional.empty();
    }

    /**
     * The behavior owner's judgement of a hire nobody has agreed to yet; empty when it gives none.
     *
     * @param playerGives the pay and, for a porter, what it carries for the player
     */
    default Optional<Quote> hireQuote(UUID actorId, UUID playerId, String work, int minutes, List<Stack> playerGives) {
        return Optional.empty();
    }

    /**
     * The behavior owner's judgement of a planting nobody has agreed to yet, at the block the player
     * is looking at now, which the owner remembers for the consent window; empty when it gives none.
     *
     * @param playerGives exactly one of {@code itemKey} when it is the player's own, else the price
     */
    default Optional<Quote> plantQuote(UUID actorId, UUID playerId, String itemKey, List<Stack> playerGives) {
        return Optional.empty();
    }

    /**
     * The behavior owner's judgement of a placing of the player's own blocks nobody has agreed to
     * yet, from the block the player is looking at now and along the way they face, which the owner
     * remembers for the consent window; it gives and asks nothing more. Empty when it gives none.
     *
     * @param blocks the player's blocks, one kind
     */
    default Optional<Quote> placeQuote(UUID actorId, UUID playerId, Stack blocks) {
        return Optional.empty();
    }
}
