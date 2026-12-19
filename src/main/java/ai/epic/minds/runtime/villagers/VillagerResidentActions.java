package ai.epic.minds.runtime.villagers;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.minds.runtime.dialogue.ResidentActionPort;
import ai.epic.villagers.api.EpicAiVillagersApi;
import ai.epic.villagers.api.VillagerPlaceOption;
import ai.epic.villagers.api.VillagerPlayerApproval;
import ai.epic.villagers.api.VillagerPlayerDecision;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerRequestOffer;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Asks Villagers to have a resident act, through its public {@code VillagerRequestService}.
 *
 * <p>This is the only place EpicAI-Minds turns a conversation's wish into a request, and it only
 * asks: Villagers judges each request against its own policy and carries out what it accepts
 * through Core as the resident's owner. A gift or judged native merchant open completes only on the owner's physical
 * session confirmation. Both gift gestures share this open and its private delivery watch. Empty or exceptional results never trigger a second open. Requests are made as the holder
 * {@link VillagerConversationHolds#HOLDER}, the same key as the conversation's hold, so Villagers
 * lets the request run over that hold and lets a newer request replace an older one. Every call
 * needs the server thread and the same enabled Villagers API instance this adapter was built
 * with; otherwise it answers empty or {@code villagers_unavailable} and touches nothing.
 * A kind of request a newer Villagers offers and this build cannot ask for is left out of an offer
 * ({@link #kind}), so the kinds it does know stay on offer. What a resident sells and buys, and
 * Villagers' judgement of an exchange before anyone agrees to it, are read through
 * {@link VillagerPriceReads}; a read that is refused or fails is empty, and a trade is then
 * judged only when it is submitted.
 *
 * <p>Each kind asks for a bounded time ({@link #maxTicks}); Villagers ends the request itself when
 * that passes. A {@code GO_TO} or a {@code LEAD} (Villagers API 3.2: the resident shows the player
 * the way, waiting when they fall behind) names a place by the label Villagers offered: the label is looked
 * up again in a fresh offer at submission, so a place that is no longer valid is refused here as
 * {@code place_unknown}. A {@code SELL_FROM_STORE} (API 3.4) has the resident fetch what its
 * village's store spares and sell it to the player; it gets the whole five minutes, the fetch being
 * a walk. A {@code CRAFT_TO_ORDER} (API 3.5) has a crafter make one kind of item to the player's
 * order, from materials the player hands over first and its own or its village's spare, and sell it
 * at delivery; it gets the whole five minutes too. A {@code HIRE} (API 3.6) is asked for exactly the
 * minutes agreed, its work the ask's place, the player's emeralds its pay and any other goods what a
 * porter carries; like following, its running out of time is how it ends well. A {@code PLANT}
 * (API 3.7) plants the one sapling or seed the ask names where the player was looking when it was
 * judged, which Villagers remembers for the consent window. A {@code PLACE_BLOCKS} (Villagers'
 * {@code PLACE}, API 3.9) places the player's own blocks, the one line it names, from where the
 * player was looking along the way it faced when judged, remembered the same way. A request that takes
 * items from the player is prepared as an immutable owner offer. Villagers can also fulfill an
 * explicit gift from an exact physical drop under that original offer. An ordinary payment
 * still needs its physical exchange and cannot be proven by a ground pickup. No caller-minted consent exists, and direct submit refuses player costs. Villagers' outcome and refusal codes
 * pass through unchanged. A request that completed or was cancelled by its holder reads as
 * succeeded. Running out of time is how following, waiting and guarding normally end, so for those
 * it reads as succeeded too; for an errand with an end of its own, such as a walk to a place or a
 * hand-over, it means the errand was not finished and reads as failed.
 */
public final class VillagerResidentActions implements ResidentActionPort {
    private final EpicAiVillagersApi api;
    private final BooleanSupplier serverThread;
    private final BooleanSupplier available;
    private final VillagerWindowGiftThanks windowThanks;

    /**
     * @param available whether Villagers is still enabled and still provides {@code api}
     */
    public VillagerResidentActions(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available) {
        this(api, serverThread, available, null);
    }

    VillagerResidentActions(EpicAiVillagersApi api, BooleanSupplier serverThread, BooleanSupplier available,
                            VillagerWindowGiftThanks windowThanks) {
        this.windowThanks = windowThanks;
        this.api = Objects.requireNonNull(api, "api");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.available = Objects.requireNonNull(available, "available");
    }

    /** Reads availability from the live owner for these exact parties, without opening a window. */
    @Override
    public boolean giftAvailable(UUID actor, UUID character, UUID player) {
        if (!usable()) { return false; }
        try {
            var result = api.requests().giftAvailable(VillagerConversationHolds.HOLDER, new ActorId(actor), character, player);
            return result.outcome() == ApiOutcome.SUCCESS && result.value().orElse(false);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** Calls the owner on the server thread; only its physically OPEN result confirms the supplied session UUID. */
    @Override
    public CompletionStage<Optional<UUID>> openGift(UUID actor, UUID character, UUID player) {
        if (!usable()) { return CompletableFuture.completedFuture(Optional.empty()); }
        var watch = windowThanks == null ? null : windowThanks.beforeOpen(actor, character, player);
        var opening = openWindow(actor, character, player);
        if (watch != null) { windowThanks.opened(watch, opening); }
        return opening;
    }

    private CompletionStage<Optional<UUID>> openWindow(UUID actor, UUID character, UUID player) {
        try {
            return api.requests().openGift(VillagerConversationHolds.HOLDER, new ActorId(actor), character, player)
                    .thenApply(result -> switch (result.outcome()) {
                        case SUCCESS -> Optional.of(result.value().orElseThrow());
                        case ACCEPTED, UNAVAILABLE, FAILED -> throw new IllegalStateException("gift_open_unconfirmed");
                        default -> Optional.empty();
                    });
        } catch (NoSuchMethodError | AbstractMethodError unsupported) {
            return CompletableFuture.completedFuture(Optional.empty());
        } catch (RuntimeException | LinkageError unknown) {
            return CompletableFuture.failedFuture(unknown);
        }
    }

    /** Opens the current owner's single judged recipe. Only the original native result take settles it. */
    @Override
    public CompletionStage<Optional<UUID>> openMerchant(Ask ask) {
        boolean store = ask.kind() == Kind.SELL_FROM_STORE;
        if (!usable() || !(store || ask.kind() == Kind.TRADE) || ask.residentGives().size() != 1
                || ask.playerGives().isEmpty() || ask.playerGives().size() > 2 || !supportsMerchant()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        try {
            var kind = store ? VillagerRequestKind.SELL_FROM_STORE : VillagerRequestKind.TRADE;
            if (read(ask.actorId(), ask.playerId()).filter(offer -> offer.actorId().value().equals(ask.actorId())
                    && offer.identityId().equals(ask.characterId()) && offer.available().contains(kind)).isEmpty()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            var original = request(ask);
            return api.requests().openMerchant(original).thenApply(result -> switch (result.outcome()) {
                case SUCCESS -> Optional.of(result.value().orElseThrow());
                case ACCEPTED, UNAVAILABLE, FAILED -> throw new IllegalStateException("merchant_open_unconfirmed");
                default -> Optional.empty();
            });
        } catch (NoSuchMethodError | AbstractMethodError unsupported) {
            return CompletableFuture.completedFuture(Optional.empty());
        } catch (RuntimeException | LinkageError unknown) {
            return CompletableFuture.failedFuture(unknown);
        }
    }

    private boolean supportsMerchant() {
        try {
            var version = api.apiVersion();
            return version != null && version.supports(new ai.epic.villagers.api.VillagersApiVersion(6, 3));
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    @Override
    public Optional<Offer> offer(UUID actorId, UUID playerId) {
        return read(actorId, playerId).map(offer -> {
            EnumSet<Kind> can = EnumSet.noneOf(Kind.class);
            offer.available().forEach(kind -> kind(kind.name()).ifPresent(can::add));
            Map<Kind, String> cannot = new EnumMap<>(Kind.class);
            offer.unavailable().forEach((kind, code) -> kind(kind.name()).ifPresent(known -> cannot.put(known, code)));
            boolean merchant = supportsMerchant();
            return new Offer(can, cannot, offer.places().stream().map(VillagerPlaceOption::label).toList(),
                    offer.running().filter(VillagerRequestStatus::live).flatMap(running -> kind(running.kind().name())
                            .map(known -> new Running(running.requestId().value(), known,
                                    VillagerConversationHolds.HOLDER.equals(running.holder())))),
                    can.contains(Kind.TRADE) && merchant, can.contains(Kind.SELL_FROM_STORE) && merchant);
        });
    }

    @Override public Answer submit(Ask ask) {
        Objects.requireNonNull(ask);
        if (!usable()) { return Answer.refused("villagers_unavailable"); }
        if (ask.kind().takesFromPlayer()) { return Answer.refused("approval_required"); }
        try {
            VillagerResidentRequest request = request(ask);
            if (request == null) { return Answer.refused(unresolved(ask)); }
            var result = api.requests().submit(request);
            return (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) ? Answer.accepted(result.value().orElseThrow().value(), result.code())
                    : Answer.refused(result.code());
        } catch (RuntimeException | LinkageError unavailable) { return Answer.refused("villagers_request_failed"); }
    }

    @Override public PreparedApproval prepareApproval(Ask ask) {
        return prepare(ask, false);
    }

    /** Only an explicitly free one-way gift may also be settled from its donor's physical drop. */
    @Override public PreparedApproval prepareGiftApproval(Ask ask) {
        if (ask.kind() != Kind.TAKE || ask.playerGives().isEmpty() || !ask.residentGives().isEmpty()) {
            return PreparedApproval.refused("not_a_gift");
        }
        return prepare(ask, true);
    }

    private PreparedApproval prepare(Ask ask, boolean freeGift) {
        Objects.requireNonNull(ask);
        if (!usable()) { return PreparedApproval.refused("villagers_unavailable"); }
        if (!ask.kind().takesFromPlayer() || ask.kind() == Kind.TRADE || ask.kind() == Kind.SELL_FROM_STORE) {
            return PreparedApproval.refused("approval_not_available");
        }
        try {
            VillagerResidentRequest request = request(ask);
            if (request == null) { return PreparedApproval.refused(unresolved(ask)); }
            var version = freeGift ? api.apiVersion() : null;
            var owner = api.requests();
            boolean groundGift = version != null && version.supports(new ai.epic.villagers.api.VillagersApiVersion(6, 6));
            var result = groundGift ? owner.prepareGiftApproval(request) : owner.prepareApproval(request);
            if (!result.succeeded()) { return PreparedApproval.refused(result.code()); }
            var offer = result.value().orElseThrow();
            if (!request.equals(offer.request())) { return PreparedApproval.refused("approval_terms_changed"); }
            return new PreparedApproval(Optional.of(new ApprovalOffer(offer.offerId(), ask, offer.expiresAt())), result.code(), groundGift);
        } catch (RuntimeException | LinkageError unavailable) { return PreparedApproval.refused("approval_unavailable"); }
    }

    /** Withdraws ground eligibility only. The owner keeps an already-claimed result and every genuine player vote. */
    @Override public void withdrawGiftApproval(ApprovalOffer offer) {
        if (!usable()) { return; }
        try {
            var version = api.apiVersion();
            if (version != null && version.supports(new ai.epic.villagers.api.VillagersApiVersion(6, 6))) {
                api.requests().withdrawGiftApproval(VillagerConversationHolds.HOLDER, offer.id(), offer.ask().playerId());
            }
        } catch (RuntimeException | LinkageError unavailable) { /* The owner's original expiry still applies. */ }
    }

    @Override public Optional<Approval> decideApproval(ApprovalOffer offer, UUID currentPlayerId, boolean agreed) {
        Objects.requireNonNull(offer); Objects.requireNonNull(currentPlayerId);
        if (!usable() || !offer.ask().playerId().equals(currentPlayerId)) { return Optional.empty(); }
        try {
            var result = api.requests().decideApproval(VillagerConversationHolds.HOLDER, offer.id(), currentPlayerId,
                    agreed ? VillagerPlayerDecision.AGREE : VillagerPlayerDecision.DECLINE);
            return result.succeeded() ? projectApproval(offer, result.value().orElseThrow()) : Optional.empty();
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); } // Unknown, never a no-transfer verdict.
    }

    @Override public Optional<Approval> approval(ApprovalOffer offer) {
        Objects.requireNonNull(offer);
        if (!usable()) { return Optional.empty(); }
        try {
            var result = api.requests().approval(VillagerConversationHolds.HOLDER, offer.id(), offer.ask().playerId());
            return result.succeeded() ? projectApproval(offer, result.value().orElseThrow()) : Optional.empty();
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); }
    }

    private static Optional<Approval> projectApproval(ApprovalOffer offer, VillagerPlayerApproval owner) {
        if (!offer.id().equals(owner.offerId())) { return Optional.empty(); }
        var original = owner.requestStatus();
        if (original.isPresent()) {
            var status = original.orElseThrow();
            Ask expected = offer.ask();
            if (!owner.requestId().equals(Optional.of(status.requestId()))
                    || !VillagerConversationHolds.HOLDER.equals(status.holder())
                    || !new ActorId(expected.actorId()).equals(status.actorId())
                    || !expected.characterId().equals(status.identityId()) || !expected.playerId().equals(status.playerId())
                    || !kind(status.kind().name()).filter(expected.kind()::equals).isPresent()) { return Optional.empty(); }
        }
        ApprovalState state = ApprovalState.valueOf(owner.state().name());
        boolean paid = state == ApprovalState.SUBMITTED && original.filter(status ->
                status.state() == VillagerRequestState.COMPLETED && status.kind().name().equals("TAKE")
                        && status.exchangeId().isPresent()).isPresent();
        return Optional.of(new Approval(owner.offerId(), state, owner.requestId().map(VillagerRequestId::value),
                original.map(VillagerResidentActions::projectProgress), paid, state == ApprovalState.SUBMITTED
                        && original.filter(status -> completedGroundGift(offer, status)).isPresent(), owner.code()));
    }

    private static boolean completedGroundGift(ApprovalOffer offer, VillagerRequestStatus status) {
        if (status.state() != VillagerRequestState.COMPLETED || status.kind() != VillagerRequestKind.TAKE
                || !status.outcomeCode().equals("ground_gift_received") || status.exchangeId().isPresent()
                || !status.requestId().value().equals(offer.id()) || !offer.ask().residentGives().isEmpty()
                || offer.ask().playerGives().size() != 1) { return false; }
        var promised = offer.ask().playerGives().getFirst();
        return status.groundPickup().filter(pickup -> pickup.item().value().equals(promised.itemKey())
                && pickup.amount() == promised.count()).isPresent();
    }

    private VillagerResidentRequest request(Ask ask) {
        VillagerRequestAction action = switch (ask.kind()) {
            case FOLLOW -> new VillagerRequestAction.Follow();
            case STAY -> new VillagerRequestAction.Stay();
            case COME_HERE -> new VillagerRequestAction.ComeHere();
            case DEFEND -> new VillagerRequestAction.Defend();
            case GO_TO -> read(ask.actorId(), ask.playerId()).stream().flatMap(offer -> offer.places().stream())
                .filter(option -> option.label().equals(ask.place().orElse(""))).findFirst()
                .map(option -> new VillagerRequestAction.GoTo(option.place())).orElse(null);
            case LEAD -> read(ask.actorId(), ask.playerId()).stream().flatMap(offer -> offer.places().stream())
                .filter(option -> option.label().equals(ask.place().orElse(""))).findFirst()
                .map(option -> new VillagerRequestAction.Lead(option.place())).orElse(null);
            case FIGHT -> ask.target().map(VillagerRequestAction.Fight::new).orElse(null);
            case GIVE -> new VillagerRequestAction.Give(lines(ask.residentGives()));
            case TAKE -> new VillagerRequestAction.Take(lines(ask.playerGives()));
            case TRADE -> new VillagerRequestAction.Trade(lines(ask.residentGives()), lines(ask.playerGives()));
            case SELL_FROM_STORE -> new VillagerRequestAction.SellFromStore(lines(ask.residentGives()),
                lines(ask.playerGives()));
            case CRAFT_TO_ORDER -> ask.residentGives().size() != 1 ? null
                : new VillagerRequestAction.CraftToOrder(lines(ask.residentGives()).getFirst(),
                lines(ask.playerGives()));
            case HIRE -> ask.place().map(work -> new VillagerRequestAction.Hire(VillagerPriceReads.work(work),
                lines(ask.playerGives().stream().filter(stack -> !isCurrency(stack)).toList()),
                lines(ask.playerGives().stream().filter(VillagerResidentActions::isCurrency).toList())))
                .orElse(null);
            case PLANT -> ask.residentGives().size() != 1 ? null : new VillagerRequestAction.Plant(
                new ItemKey(ask.residentGives().getFirst().itemKey()), lines(ask.playerGives()));
            case PLACE_BLOCKS -> ask.playerGives().size() != 1 ? null
                : new VillagerRequestAction.Place(lines(ask.playerGives()).getFirst());
        };
        if (action == null) { return null; }
        return new VillagerResidentRequest(VillagerConversationHolds.HOLDER, new ActorId(ask.actorId()),
                ask.characterId(), ask.playerId(), action, ask.kind() == Kind.HIRE
                ? ask.minutes() * VillagerRequestService.HIRE_MINUTE_TICKS : maxTicks(ask.kind()));
    }

    private static String unresolved(Ask ask) {
        return ask.kind() == Kind.GO_TO || ask.kind() == Kind.LEAD ? "place_unknown"
                : ask.kind() == Kind.CRAFT_TO_ORDER ? "not_made_here" : ask.kind() == Kind.HIRE ? "work_unknown"
                : ask.kind() == Kind.PLANT ? "not_plantable" : ask.kind() == Kind.PLACE_BLOCKS ? "not_placeable" : "target_not_visible";
    }

    private static Progress projectProgress(VillagerRequestStatus status) {
        boolean succeeded = switch (status.state()) {
            case FAILED -> false;
            case EXPIRED -> switch (status.kind()) { case FOLLOW, STAY, DEFEND, HIRE -> true; default -> false; };
            default -> true;
        };
        return new Progress(!status.live(), succeeded, status.outcomeCode());
    }

    @Override
    public Optional<Progress> progress(UUID requestId) {
        Objects.requireNonNull(requestId, "requestId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            ApiResult<VillagerRequestStatus> result = api.requests().status(new VillagerRequestId(requestId));
            if (!result.succeeded()) {
                return Optional.empty();
            }
            VillagerRequestStatus status = result.value().orElseThrow();
            if (!status.requestId().value().equals(requestId) || !VillagerConversationHolds.HOLDER.equals(status.holder())) {
                return Optional.empty();
            }
            return Optional.of(projectProgress(status));
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public void cancel(UUID requestId) {
        Objects.requireNonNull(requestId, "requestId");
        if (!usable()) {
            return;
        }
        try {
            api.requests().cancel(VillagerConversationHolds.HOLDER, new VillagerRequestId(requestId));
        } catch (RuntimeException | LinkageError failure) {
            // Villagers ends every request on its own once its time is up.
        }
    }

    /**
     * How long each kind is asked for, in server ticks, within Villagers' five-minute limit. A walk
     * gets all of it: on the test server a walk home of some ninety blocks was not done in two minutes.
     */
    static int maxTicks(Kind kind) {
        return switch (kind) {
            case FOLLOW, STAY, DEFEND, GO_TO, LEAD, SELL_FROM_STORE, CRAFT_TO_ORDER, PLANT, PLACE_BLOCKS -> 6_000;
            case HIRE -> VillagerRequestService.MAX_HIRE_TICKS;
            case FIGHT -> 1_200;
            case COME_HERE, GIVE, TAKE, TRADE -> 600;
        };
    }

    @Override
    public Optional<Prices> prices(UUID actorId, UUID playerId) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.prices(api, actorId, playerId);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> quote(UUID actorId, UUID playerId, List<Stack> residentGives, List<Stack> playerGives) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable() || (residentGives.isEmpty() && playerGives.isEmpty())) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.quote(api, actorId, playerId, residentGives, playerGives);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Prices> storePrices(UUID actorId, UUID playerId) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.storePrices(api, actorId, playerId);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> storeQuote(UUID actorId, UUID playerId, List<Stack> storeGives, List<Stack> playerGives) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable() || storeGives.isEmpty() || playerGives.isEmpty()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.storeQuote(api, actorId, playerId, storeGives, playerGives);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<CraftOffer> craftOffer(UUID actorId, UUID playerId) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.craftOffer(api, actorId, playerId);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> craftQuote(UUID actorId, UUID playerId, Stack made, List<Stack> playerGives) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(made, "made");
        if (!usable() || playerGives.isEmpty()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.craftQuote(api, actorId, playerId, made, playerGives);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<HireOffer> hireOffer(UUID actorId, UUID playerId) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.hireOffer(api, actorId, playerId);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> hireQuote(UUID actorId, UUID playerId, String work, int minutes, List<Stack> playerGives) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable() || minutes < 1 || playerGives.isEmpty()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.hireQuote(api, actorId, playerId, work, minutes, playerGives);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> plantQuote(UUID actorId, UUID playerId, String itemKey, List<Stack> playerGives) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(itemKey, "itemKey");
        if (!usable() || playerGives.isEmpty()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.plantQuote(api, actorId, playerId, itemKey, playerGives);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Quote> placeQuote(UUID actorId, UUID playerId, Stack blocks) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(blocks, "blocks");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            return VillagerPriceReads.placeQuote(api, actorId, playerId, blocks);
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** Whether a line of what the player hands over is pay, rather than goods a porter carries. */
    private static boolean isCurrency(Stack stack) {
        return stack.itemKey().equals(VillagerPriceReads.CURRENCY.value());
    }

    private Optional<VillagerRequestOffer> read(UUID actorId, UUID playerId) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(playerId, "playerId");
        if (!usable()) {
            return Optional.empty();
        }
        try {
            ApiResult<VillagerRequestOffer> result =
                    api.requests().offer(VillagerConversationHolds.HOLDER, new ActorId(actorId), playerId);
            return result.succeeded() ? result.value() : Optional.empty();
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    private boolean usable() {
        try {
            return serverThread.getAsBoolean() && available.getAsBoolean();
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /**
     * This plugin's kind of request by Villagers' name for it; empty for a kind a newer Villagers
     * has and this build cannot ask for. Such a kind is never one of this plugin's own requests.
     */
    static Optional<Kind> kind(String villagersName) {
        try {
            return Optional.of("PLACE".equals(villagersName) ? Kind.PLACE_BLOCKS : Kind.valueOf(villagersName));
        } catch (IllegalArgumentException unknown) {
            return Optional.empty();
        }
    }

    private static List<ExchangeLine> lines(List<Stack> stacks) {
        return stacks.stream().map(stack -> new ExchangeLine(new ItemKey(stack.itemKey()), stack.count())).toList();
    }
}
