package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.ProposedAction;
import ai.epic.minds.runtime.dialogue.ActionMenu.Resolution;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Answer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Ask;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Offer;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Prices;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Progress;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Quote;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Running;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Stack;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import static ai.epic.minds.runtime.dialogue.ResidentRequestQuotes.items;
import static ai.epic.minds.runtime.dialogue.ResidentRequestQuotes.quote;

/**
 * Carries out what a resident decides to do for the player it is talking with, one conversation
 * at a time.
 *
 * <p>{@link PlayerDialogueService} asks this owner for a turn's {@link ActionMenu} before the
 * model is called, hands it the {@link ProposedAction} of a reply once that reply has been
 * published, sweeps it once a second and tells it when the conversation ends. This owner holds,
 * for each player in conversation, the request the resident is carrying out for them, how the last
 * one ended, and an offer waiting for the player's consent. It moves nothing itself: every request
 * goes through the {@link ResidentActionPort}, whose implementer judges it and does the work.
 *
 * <p>A proposal is judged against a menu built at that moment, not the one the model saw. A
 * request that would take items from the player ({@link Kind#takesFromPlayer}) is never submitted
 * on the model's word. A carried or village Store sale needs a native merchant result take. Other
 * item-cost requests use a CUSTOM [Agree] on the immutable owner-issued offer before its UTC expiry.
 * A free gift stays bound to its original approval and request until Villagers confirms the
 * original ground pickup or inventory exchange. The active conversation keeps that distinction
 * for receipt questions and sends its own player one resident reply.
 * There is no raw consent field or right-click fallback. A trade is first put to the behavior owner's judgement
 * ({@link ResidentActionPort#quote}) where it gives one: a trade the owner would refuse, most
 * often because the character agreed to less than its own price, is never offered to the player,
 * and the refusal is available to the character on its next turn.
 * A trade or a paid errand (a store sale, an order, a hire, a planting or a placing) whose owner
 * gives no judgement at all, a read that failed or was unusable, is refused {@code quote_unavailable}
 * and never put to the player: a player is not asked to agree to something nobody judged. A refusal, a lapsed offer and
 * a request that ends badly each report through the supplied status sink. Player chat stays quiet.
 * A newly accepted request replaces the one before it, as the behavior owner's does.
 *
 * <p>A resident is paid for what it tells of another player only for pay ({@link PaidTalk}) the
 * same way: a {@code take} that names somebody it offered to tell of this turn becomes a request
 * for exactly that offer's price, whatever the reply asked for, and waits for the player's
 * exact [Agree] like any other; so does a take that names nobody but asks for exactly the price of
 * the one person on offer, in emeralds alone ({@link #unnamedSale}). Only when the behavior owner
 * reports that hand-over done is the player counted as having paid, by its durable receipt, for the
 * rest of this conversation, and the sale handed on, with the id of the take that paid for it, to
 * keep its receipt for later ones and count it in Core's economy; a request refused, failed or lost
 * unlocks nothing, and a {@code take} naming somebody who was not on offer is refused outright,
 * so that nobody pays for nothing.
 *
 * <p>When the conversation ends, following and guarding end with it, because they mean staying
 * with the player; an errand already under way (a walk, a wait, a handover, a fight) runs to its
 * own end. Such an errand is still watched, by {@link #sweepErrands}, for one purpose: so that how
 * it ended reaches the operator log. At most {@link #MAX_ERRANDS} are watched; the oldest is
 * dropped with a line saying so. An errand still running when someone next talks to that resident
 * is taken up by the new conversation: the behavior owner lets it go on moving the resident, so
 * the character is told it is on an errand from before and may stop it, but nobody is told when it
 * ends and it never counts as keeping the player company. With no port, which is Villagers
 * absent, a menu is empty and nothing is offered to the model. Server thread only; calls are short
 * and nothing blocks.
 *
 * <p>{@link ConversationDiagnostics} records proposals, merchant terms and request
 * outcomes without recording the conversation text.
 */
public final class ConversationActions {
    /** Errands watched after their conversations ended, so that their ends are logged. */
    static final int MAX_ERRANDS = 64;

    private final Supplier<Optional<ResidentActionPort>> port;
    private final Function<UUID, ActionSenses> senses;
    private final BiConsumer<UUID, String> notice;
    final ConversationDiagnostics diagnostics;
    private final ConversationApprovals approvals;
    private final BiConsumer<DialogueTarget, String> giftReply;
    private final Map<UUID, State> states = new HashMap<>();
    private final Deque<Errand> errands = new ArrayDeque<>();

    /**
     * @param port the behavior owner's port, resolved at each use so a lost provider offers nothing
     * @param senses what the resident with this Core actor id carries and sees now
     * @param notice sends a player one plain status line
     */
    public ConversationActions(Supplier<Optional<ResidentActionPort>> port, Function<UUID, ActionSenses> senses,
                               BiConsumer<UUID, String> notice) {
        this(port, senses, notice, line -> { });
    }

    /**
     * @param log receives one operator line for each request's refusal, offer, submission and end
     */
    public ConversationActions(Supplier<Optional<ResidentActionPort>> port, Function<UUID, ActionSenses> senses,
                               BiConsumer<UUID, String> notice, Consumer<String> log) {
        this(port, senses, notice, log, (ConversationApprovals) null);
    }

    /** The real owner-approval workflow, absent only for an owner with no financial UI. */
    public ConversationActions(Supplier<Optional<ResidentActionPort>> port, Function<UUID, ActionSenses> senses,
                               BiConsumer<UUID, String> notice, Consumer<String> log, ConversationApprovals approvals) {
        this(port, senses, notice, log, approvals, (target, text) -> { });
    }

    /** The private resident reply is sent to the original participant only after a confirmed gift exchange. */
    public ConversationActions(Supplier<Optional<ResidentActionPort>> port, Function<UUID, ActionSenses> senses,
                               BiConsumer<UUID, String> notice, Consumer<String> log, ConversationApprovals approvals,
                               BiConsumer<DialogueTarget, String> giftReply) {
        this.port = Objects.requireNonNull(port, "port");
        this.senses = Objects.requireNonNull(senses, "senses");
        this.notice = Objects.requireNonNull(notice, "notice");
        this.diagnostics = new ConversationDiagnostics(log);
        this.approvals = approvals;
        this.giftReply = Objects.requireNonNull(giftReply, "giftReply");
        if (approvals != null) { approvals.bindResults(this::accepted, this::giftDeclined); }
    }

    public CompletableFuture<Boolean> paidTalkReady(DialogueTarget target) {
        return approvals == null ? CompletableFuture.completedFuture(false) : approvals.ready(target);
    }

    /** An owner with no port: residents talk and are offered nothing to do. */
    public static ConversationActions none() {
        return new ConversationActions(Optional::empty, actor -> ActionSenses.NOTHING, (player, text) -> { });
    }

    /** The menu for a turn about to be generated, or empty when nothing can be asked of the resident. */
    public synchronized Optional<ActionMenu> menu(DialogueTarget target) {
        Objects.requireNonNull(target, "target");
        Optional<ResidentActionPort> provider = provider();
        if (provider.isEmpty()) {
            return Optional.empty();
        }
        State known = states.get(target.playerId());
        if (known != null) {
            refresh(provider.orElseThrow(), target, known);
        }
        Optional<Offer> offer;
        ActionSenses sensed;
        try {
            offer = provider.orElseThrow().offer(target.actorId(), target.playerId());
            sensed = Objects.requireNonNull(senses.apply(target.actorId()), "senses");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
        State state = offer.map(offered -> takeUp(target, known, offered)).orElse(known);
        Optional<String> lastDone = Optional.ofNullable(state).map(current -> current.lastDone);
        if (approvals != null) {
            lastDone = approvals.currentGift(target)
                    .map(gift -> "you requested " + GiftRequestWords.items(gift.ask().playerGives())
                            + "; the player has not completed this gift")
                    .or(() -> Optional.ofNullable(state).map(current -> current.lastDone));
        }
        var recent = lastDone;
        return offer.map(offered -> new ActionMenu(offered, sensed,
                Optional.ofNullable(state).filter(State::running).map(running -> running.doing),
                recent,
                offered.available().contains(Kind.TRADE) || offered.available().contains(Kind.GIVE)
                        ? prices(provider.orElseThrow(), target) : Optional.empty(),
                offered.available().contains(Kind.SELL_FROM_STORE) || offered.available().contains(Kind.PLANT)
                        ? storePrices(provider.orElseThrow(), target) : Optional.empty(),
                offered.available().contains(Kind.CRAFT_TO_ORDER)
                        ? craftOffer(provider.orElseThrow(), target) : Optional.empty(),
                offered.available().contains(Kind.HIRE)
                        ? hireOffer(provider.orElseThrow(), target) : Optional.empty()));
    }

    /** Reads gift-window availability only for this turn's explicit offer and exact resident identity. */
    boolean giftAvailable(DialogueTarget target) {
        try {
            return port.get().filter(owner -> owner.giftAvailable(target.actorId(), target.characterId(), target.playerId())).isPresent();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    /** A model can request only a real empty window, after the words and owner authority have been revalidated. */
    void afterGift(DialogueTarget target, boolean eligible) {
        if (!eligible) {
            diagnostics.replyLine(target, "open_gift", "unavailable");
            return;
        }
        ResidentActionPort.requestGiftWindow(port, target.actorId(), target.characterId(), target.playerId())
                .whenComplete((sessionId, error) -> {
                    String outcome = error != null || sessionId == null ? "unconfirmed"
                            : sessionId.isPresent() ? "opened" : "unavailable";
                    diagnostics.replyLine(target, "open_gift", outcome);
                });
    }

    /** An original one-way gift still awaiting a click or the physical exchange. */
    boolean awaitingGift(DialogueTarget target) {
        State state = states.get(target.playerId());
        return (approvals != null && approvals.awaitingGift(target))
                || (state != null && state.running() && state.gift != null && sameParties(state.gift.ask(), target));
    }

    /** Read-only terms of this player's displayed gift, while its original owner still accepts a decision. */
    Optional<AgreementButtons.Offer> actionableGift(DialogueTarget target) {
        return approvals == null ? Optional.empty() : approvals.actionableGift(target);
    }

    /** The most recent gift that this conversation's original request actually finished handing over. */
    Optional<GiftRequestWords.Delivery> deliveredGift(DialogueTarget target) {
        State state = states.get(target.playerId());
        return state == null ? Optional.empty() : Optional.ofNullable(state.deliveredGift)
                .filter(delivery -> sameParties(delivery.ask(), target));
    }

    /** The original one-way offer this player declined during this conversation. */
    Optional<ResidentActionPort.ApprovalOffer> playerDeclinedGift(DialogueTarget target) {
        State state = states.get(target.playerId());
        return state == null ? Optional.empty() : Optional.ofNullable(state.playerDeclinedGift)
                .filter(offer -> sameParties(offer.ask(), target));
    }

    private void giftDeclined(DialogueTarget target, ResidentActionPort.ApprovalOffer offer) {
        State state = states.get(target.playerId());
        if (state != null && sameParties(offer.ask(), target)) { state.playerDeclinedGift = offer; }
    }

    /** Starts fresh receipt and refusal wording when the player offers another gift. */
    void forgetGiftOutcome(DialogueTarget target) {
        State state = states.get(target.playerId());
        if (state != null) {
            if (deliveredGift(target).isPresent()) { state.deliveredGift = null; }
            if (playerDeclinedGift(target).isPresent()) { state.playerDeclinedGift = null; }
        }
    }

    private static boolean sameParties(Ask gift, DialogueTarget target) {
        return gift != null && gift.actorId().equals(target.actorId()) && gift.characterId().equals(target.characterId())
                && gift.playerId().equals(target.playerId());
    }

    /** Whether an existing action or player decision still needs this conversation at a social goodbye. */
    synchronized boolean hasUnfinishedAction(DialogueTarget target) {
        State state = states.get(target.playerId());
        return (state != null && state.running()) || (approvals != null && approvals.awaiting(target));
    }

    /** What the resident may be hired for now; empty when its owner cannot say. */
    private static Optional<ResidentActionPort.HireOffer> hireOffer(ResidentActionPort provider, DialogueTarget target) {
        try {
            return Objects.requireNonNull(provider.hireOffer(target.actorId(), target.playerId()), "hireOffer");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** What the resident makes to order now; empty when its owner cannot say. */
    private static Optional<ResidentActionPort.CraftOffer> craftOffer(ResidentActionPort provider,
                                                                       DialogueTarget target) {
        try {
            return Objects.requireNonNull(provider.craftOffer(target.actorId(), target.playerId()), "craftOffer");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** What the village's store spares through the resident now; empty when its owner cannot say. */
    private static Optional<Prices> storePrices(ResidentActionPort provider, DialogueTarget target) {
        try {
            return Objects.requireNonNull(provider.storePrices(target.actorId(), target.playerId()), "storePrices");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** What the resident sells and buys now; empty when its owner keeps no prices or cannot say. */
    private static Optional<Prices> prices(ResidentActionPort provider, DialogueTarget target) {
        try {
            return Objects.requireNonNull(provider.prices(target.actorId(), target.playerId()), "prices");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /**
     * Takes up a request of this plugin's that an earlier talk left running, so that this talk's
     * resident knows it is on that errand and can stop it.
     */
    private State takeUp(DialogueTarget target, State known, Offer offer) {
        Optional<Running> leftOver = offer.running().filter(Running::ours);
        if (leftOver.isEmpty() || (known != null && known.running())) {
            return known;
        }
        Running errand = leftOver.orElseThrow();
        State state = known != null ? known : states.computeIfAbsent(target.playerId(), ignored -> new State());
        state.requestId = errand.requestId();
        state.kind = errand.kind();
        state.doing = "an errand from before this talk (" + errand.kind().word().replace('_', ' ') + ")";
        state.takenUp = true;
        errands.removeIf(watched -> watched.requestId().equals(errand.requestId()));
        return state;
    }

    /**
     * Handles only a completed, published reply. Audit absence separately from execution failure,
     * without interpreting speech as a proposal or exposing its target, items or failure text.
     * The existing action policy still decides what is offered and what needs a real consent gesture.
     */
    void afterReply(DialogueTarget target, Optional<ProposedAction> proposed, List<PaidTalk.Offer> forPay) {
        afterReply(target, proposed, forPay, Optional.empty());
    }

    void afterReply(DialogueTarget target, Optional<ProposedAction> proposed, List<PaidTalk.Offer> forPay,
                    Optional<Stack> offeredForDrop) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(forPay, "forPay");
        String kind = proposed.map(ProposedAction::action)
                .map(word -> ProposedAction.WORDS.contains(word) ? word : "unknown").orElse("none");
        diagnostics.replyLine(target, kind, proposed.isPresent() ? "proposed" : "none");
        if (proposed.isPresent()) {
            try {
                perform(target, proposed.orElseThrow(), forPay, offeredForDrop);
            } catch (RuntimeException failureToAct) {
                // The published reply stands, as before; record the boundary failure without its text.
                diagnostics.replyLine(target, kind, "failed");
            }
        }
    }

    /** As {@link #perform(DialogueTarget, ProposedAction, List)}, for a resident that offered to tell of nobody for pay. */
    public synchronized void perform(DialogueTarget target, ProposedAction proposed) {
        perform(target, proposed, List.of());
    }

    /**
     * Acts on what a published reply proposed, or tells the player why the resident could not.
     *
     * @param forPay whom the resident offered to tell of for pay in the turn that made this reply
     */
    public synchronized void perform(DialogueTarget target, ProposedAction proposed, List<PaidTalk.Offer> forPay) {
        perform(target, proposed, forPay, Optional.empty());
    }

    private synchronized void perform(DialogueTarget target, ProposedAction proposed, List<PaidTalk.Offer> forPay,
                                      Optional<Stack> offeredForDrop) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(forPay, "forPay");
        Optional<ActionMenu> menu = menu(target);
        if (menu.isEmpty()) {
            refuse(target, ActionMenu.why("unavailable"));
            return;
        }
        State state = states.computeIfAbsent(target.playerId(), ignored -> new State());
        // A take that names somebody is the resident's pay for telling of them: at the offer's price, never the reply's.
        boolean forTalk = proposed.action().equals(Kind.TAKE.word()) && !proposed.target().isBlank();
        Optional<PaidTalk.Offer> sale = !forTalk ? unnamedSale(proposed, forPay) : forPay.stream()
                .filter(offer -> PaidTalk.sameName(offer.name(), proposed.target())).findFirst();
        if (forTalk && sale.isEmpty()) {
            diagnostics.record(target, Kind.TAKE, "unresolved", "nothing_for_pay");
            refuse(target, "it has nothing to tell of " + proposed.target() + " for pay");
            return;
        }
        ProposedAction asked = sale.map(offer -> new ProposedAction(Kind.TAKE.word(), "", "", List.of(),
                List.of(new ProposedAction.Item(ActionMenu.words(PaidTalk.COIN), offer.emeralds())))).orElse(proposed);
        switch (menu.orElseThrow().resolve(asked)) {
            case Resolution.Stop _ -> {
                diagnostics.record(target, state.kind, "stopped", "asked_to_stop");
                stop(state, "stopped when asked");
            }
            case Resolution.Refused refused -> {
                diagnostics.record(target, null, "unresolved", proposed.action());
                refuse(target, refused.reason());
            }
            case Resolution.Request request -> {
                Ask ask = new Ask(target.actorId(), target.characterId(), target.playerId(), request.kind(),
                        request.place(), request.target(), request.residentGives(), request.playerGives(),
                        request.minutes());
                boolean errand = ask.kind() == Kind.SELL_FROM_STORE || ask.kind() == Kind.CRAFT_TO_ORDER
                        || ask.kind() == Kind.HIRE || ask.kind() == Kind.PLANT || ask.kind() == Kind.PLACE_BLOCKS;
                boolean judgedFirst = ask.kind() == Kind.TRADE || errand;
                Optional<ResidentActionPort> owner = judgedFirst ? provider() : Optional.empty();
                Optional<Quote> judged = judgedFirst ? quote(owner, ask) : Optional.empty();
                if (judgedFirst && judged.isEmpty()) {
                    // A trade or a paid errand is put to the player only once its owner has judged it: no answer is no offer.
                    diagnostics.record(target, ask.kind(), "refused", "quote_unavailable");
                    state.lastDone = "what you offered to do could not be worked out just now";
                    refuse(target, ActionMenu.why("quote_unavailable"));
                } else if (judged.isPresent() && !judged.orElseThrow().acceptable()) {
                    notMade(target, state, ask, judged.orElseThrow());
                } else if (ask.kind() == Kind.TRADE || ask.kind() == Kind.SELL_FROM_STORE) {
                    if (ask.kind() == Kind.TRADE ? menu.orElseThrow().carriedMerchant() : menu.orElseThrow().storeMerchant()) {
                        openMerchant(target, owner.orElseThrow(), ask);
                    } else {
                        diagnostics.record(target, ask.kind(), "refused", "merchant_unavailable");
                        notice.accept(target.playerId(), "Goods trades need the merchant window, which is not available yet.");
                    }
                } else if (ask.kind().takesFromPlayer()) {
                    if (approvals == null) { refuse(target, "the approval window is unavailable"); }
                    else {
                        diagnostics.record(target, ask.kind(), "preparing_approval", sale.isPresent() ? "for_paid_information" : "owner_offer");
                        if (ask.kind() == Kind.TAKE) { forgetGiftOutcome(target); }
                        boolean matchingDrop = sale.isEmpty() && ask.kind() == Kind.TAKE && ask.residentGives().isEmpty()
                                && offeredForDrop.filter(item -> ask.playerGives().equals(List.of(item))).isPresent();
                        approvals.prepare(target, ask, sale, matchingDrop);
                        state.lastDone = "a player approval was requested; no physical success is implied";
                    }
                } else {
                    submit(target, state, ask);
                }
            }
        }
    }

    /**
     * The sale a take means that names nobody: when only one person is for pay this turn and the take
     * asks for exactly that offer's price in emeralds and nothing else, it is that sale, named by code
     * (on 2026-11-15 the paid-talk evaluation's resident set the price and left the name out, every
     * time, and the player would have been asked for emeralds that bought nothing). Anything else is
     * an ordinary take.
     */
    static Optional<PaidTalk.Offer> unnamedSale(ProposedAction proposed, List<PaidTalk.Offer> forPay) {
        if (!proposed.action().equals(Kind.TAKE.word()) || forPay.size() != 1) {
            return Optional.empty();
        }
        PaidTalk.Offer only = forPay.getFirst();
        return ActionMenu.asked(proposed.asks()).filter(stacks -> stacks.size() == 1
                && stacks.getFirst().itemKey().equals(PaidTalk.COIN) && stacks.getFirst().count() == only.emeralds())
                .map(ignored -> only);
    }

    /**
     * Clears the proposed bill with its owner. Empty when the owner accepts it; otherwise the line the
     * resident says instead: the owner's own counter-terms when it named any, else
     * {@link MerchantSale#REFUSED_BILL}. Villager chat carries no system notices, so this line is the
     * only way the visitor learns what the resident would take.
     */
    synchronized Optional<String> refusedMerchantBill(DialogueTarget target, ActionMenu menu, ProposedAction proposal) {
        Resolution resolved = menu.resolve(proposal);
        if (!(resolved instanceof Resolution.Request request)
                || (request.kind() != Kind.TRADE && request.kind() != Kind.SELL_FROM_STORE)) {
            // Logged so an operator can tell a bill the menu could not resolve from one its owner refused.
            diagnostics.record(target, null, "refused", "bill_unresolved:" + (resolved instanceof Resolution.Refused refused
                    ? refused.reason().replace(' ', '_') : proposal.action())
                    + ":gives=" + ConversationDiagnostics.lines(proposal.gives()) + ":asks=" + ConversationDiagnostics.lines(proposal.asks()));
            refuse(target, "the proposed goods are unavailable on those terms");
            return Optional.of(MerchantSale.REFUSED_BILL);
        }
        Ask ask = new Ask(target.actorId(), target.characterId(), target.playerId(), request.kind(), request.place(),
                request.target(), request.residentGives(), request.playerGives(), request.minutes());
        Optional<Quote> decision = quote(provider(), ask);
        if (decision.isEmpty()) {
            diagnostics.record(target, ask.kind(), "refused", "quote_unavailable");
            refuse(target, ActionMenu.why("quote_unavailable"));
            return Optional.of(MerchantSale.REFUSED_BILL);
        }
        if (decision.get().acceptable()) { return Optional.empty(); }
        String spoken = notMade(target, states.computeIfAbsent(target.playerId(), ignored -> new State()), ask, decision.get());
        return Optional.of(spoken.isEmpty() ? MerchantSale.REFUSED_BILL : spoken);
    }

    /**
     * Puts a barter {@link BillCompletion} filled in to Villagers' quote and returns the resident's
     * line of what Villagers judged: the completed terms when acceptable, else the most of its goods
     * the player's offer pays for ({@code residentGivesInstead}), else the ordinary refusal. Nothing
     * opens and nothing moves; the model is told the terms, so that if the player agrees it proposes
     * exactly that trade, which is judged again and agreed by the player's own click. Empty when the
     * completed bill does not resolve to a trade or the owner cannot quote.
     */
    synchronized Optional<String> completedBill(DialogueTarget target, ActionMenu menu, ProposedAction completed) {
        if (!(menu.resolve(completed) instanceof Resolution.Request request) || request.kind() != Kind.TRADE) {
            return Optional.empty();
        }
        Ask ask = new Ask(target.actorId(), target.characterId(), target.playerId(), Kind.TRADE, request.place(),
                request.target(), request.residentGives(), request.playerGives(), request.minutes());
        Optional<Quote> decision = quote(provider(), ask);
        if (decision.isEmpty()) {
            return Optional.empty();
        }
        State state = states.computeIfAbsent(target.playerId(), ignored -> new State());
        List<Stack> residentGives = decision.get().acceptable() ? ask.residentGives() : decision.get().residentGivesInstead();
        if (residentGives.isEmpty()) {
            String spoken = notMade(target, state, ask, decision.get());
            return Optional.of(spoken.isEmpty() ? MerchantSale.REFUSED_BILL : spoken);
        }
        String yours = ResidentRequestQuotes.items(ask.playerGives());
        String mine = ResidentRequestQuotes.items(residentGives);
        state.lastDone = "by your prices you could trade " + mine + " for their " + yours
                + "; if they agree, propose exactly that trade";
        diagnostics.record(target, Kind.TRADE, "countered", "bill_completed");
        return Optional.of("For your " + yours + " I could give you " + mine + ".");
    }

    /** The native recipe is only a proposal. Opening, refusing and uncertain outcomes never submit a purchase. */
    private void openMerchant(DialogueTarget target, ResidentActionPort owner, Ask ask) {
        try {
            owner.openMerchant(ask).whenComplete((session, error) -> {
                String outcome = error != null || session == null ? "unconfirmed"
                        : session.isPresent() ? "opened" : "unavailable";
                diagnostics.record(target, ask.kind(), outcome, "native_merchant");
            });
        } catch (RuntimeException | LinkageError unavailable) {
            diagnostics.record(target, ask.kind(), "unconfirmed", "native_merchant");
        }
    }

    /**
     * Ends a proposed trade that its owner would refuse, before the player is asked to agree to
     * it. The player is told why and, when the price was too low, what the resident would take
     * instead; the character is told the same at its next turn, so it can put that to the player
     * in its own words. Returns the resident's own line of the owner's counter-terms, blank when none.
     */
    private String notMade(DialogueTarget target, State state, Ask ask, Quote judged) {
        diagnostics.record(target, ask.kind(), "refused", judged.refusal());
        var refusal = ResidentRequestQuotes.refusal(target, ask, judged);
        state.lastDone = refusal.nextTurn();
        notice.accept(target.playerId(), refusal.notice());
        return refusal.spoken();
    }



    /** Lets a waiting offer lapse and notices a request that has ended. */
    public synchronized void sweep(DialogueTarget target, int elapsedTicks) {
        State state = states.get(Objects.requireNonNull(target, "target").playerId());
        if (state == null) {
            return;
        }
        if (approvals != null) { approvals.sweep(target); }
        provider().ifPresent(provider -> refresh(provider, target, state));
    }

    /**
     * Whether the resident is, at the player's asking, on its way to, keeping beside or leading them.
     * While that is so the conversation stays open although they are apart: a follower falls behind a
     * running player, a leader walks ahead of one, and the behavior owner ends the request itself once
     * the player is truly lost. Leading was missing here until 2026-11-15, so on the test server a lead's talk
     * ended for distance as soon as the resident set off. A fight the player asked for keeps it open
     * too, a minute at most, so that the player is told how it ended though the resident chased the
     * mob out of talking distance.
     */
    public synchronized boolean keepsCompany(DialogueTarget target) {
        State state = states.get(Objects.requireNonNull(target, "target").playerId());
        return state != null && state.running() && !state.takenUp
                && (state.kind == Kind.FOLLOW || state.kind == Kind.DEFEND || state.kind == Kind.COME_HERE
                || state.kind == Kind.LEAD || state.kind == Kind.HIRE || state.kind == Kind.FIGHT);
    }

    /**
     * Forgets the conversation. A resident following or guarding the player stops doing so; any
     * other errand runs on and is watched until it ends.
     */
    public synchronized void ended(DialogueTarget target) {
        if (approvals != null) { approvals.end(target); }
        State state = states.remove(Objects.requireNonNull(target, "target").playerId());
        if (state == null || !state.running()) {
            return;
        }
        if (state.kind == Kind.FOLLOW || state.kind == Kind.DEFEND) {
            UUID requestId = state.requestId;
            diagnostics.record(target, state.kind, "cancelled", "conversation_ended");
            provider().ifPresent(provider -> {
                try {
                    provider.cancel(requestId);
                } catch (RuntimeException | LinkageError failure) {
                    // The request ends on its own; the conversation is over either way.
                }
            });
            return;
        }
        if (errands.size() >= MAX_ERRANDS) {
            Errand oldest = errands.removeFirst();
            diagnostics.record(oldest.target, oldest.kind, "forgotten", "errand_watch_full");
        }
        errands.addLast(new Errand(target, state.kind, state.requestId));
    }

    /**
     * Logs how the errands that outlived their conversations ended. Nothing else is done with
     * them: nobody is told, and nothing is cancelled. An unreadable errand is asked about again
     * at the next call.
     */
    public synchronized void sweepErrands() {
        if (errands.isEmpty()) {
            return;
        }
        Optional<ResidentActionPort> provider = provider();
        if (provider.isEmpty()) {
            return;
        }
        for (Iterator<Errand> watched = errands.iterator(); watched.hasNext();) {
            Errand errand = watched.next();
            Optional<Progress> progress;
            try {
                progress = provider.orElseThrow().progress(errand.requestId);
            } catch (RuntimeException | LinkageError failure) {
                continue;
            }
            if (progress.isPresent() && !progress.orElseThrow().ended()) {
                continue;
            }
            diagnostics.record(errand.target, errand.kind,
                    progress.map(ended -> ended.succeeded() ? "ended" : "failed").orElse("forgotten"),
                    progress.map(Progress::code).orElse("request_not_found"));
            watched.remove();
        }
    }

    /** Submits a request and takes it up as the one the resident is carrying out; false when it was refused. */
    private boolean submit(DialogueTarget target, State state, Ask ask) {
        Answer answer;
        try {
            answer = provider().map(provider -> provider.submit(ask)).orElseGet(() -> Answer.refused("unavailable"));
        } catch (RuntimeException | LinkageError failure) {
            answer = Answer.refused("unavailable");
        }
        return takeAnswer(target, state, ask, answer);
    }

    private void accepted(DialogueTarget target, ResidentActionPort.ApprovalOffer offer, Answer answer, boolean freeGift) {
        State state = states.computeIfAbsent(target.playerId(), ignored -> new State());
        if (takeAnswer(target, state, offer.ask(), answer) && freeGift) {
            state.gift = offer;
        }
    }

    private boolean takeAnswer(DialogueTarget target, State state, Ask ask, Answer answer) {
        String doing = ActionMenu.doing(ask.kind(), ask.place());
        diagnostics.record(target, ask.kind(), answer.accepted() ? "accepted" : "refused", answer.code());
        if (!answer.accepted()) {
            state.lastDone = "you could not start " + doing + ": " + ActionMenu.why(answer.code());
            refuse(target, ActionMenu.why(answer.code()));
            return false;
        }
        state.gift = null;
        state.requestId = answer.requestId().orElseThrow();
        state.kind = ask.kind();
        state.doing = doing;
        state.takenUp = false;
        return true;
    }

    private void stop(State state, String outcome) {
        if (state.running()) {
            UUID requestId = state.requestId;
            provider().ifPresent(provider -> provider.cancel(requestId));
            state.lastDone = state.doing + ": " + outcome;
            state.requestId = null;
        }
    }

    /** Reads how the running request is going and records its end. */
    private void refresh(ResidentActionPort provider, DialogueTarget target, State state) {
        if (!state.running()) {
            return;
        }
        if (state.gift != null) {
            refreshGift(provider, target, state);
            return;
        }
        Optional<Progress> progress;
        try {
            progress = provider.progress(state.requestId);
        } catch (RuntimeException | LinkageError failure) {
            return; // Unknown this time; the next sweep asks again.
        }
        if (progress.isPresent() && !progress.orElseThrow().ended()) {
            return;
        }
        boolean stays = state.kind == Kind.FOLLOW || state.kind == Kind.STAY || state.kind == Kind.DEFEND;
        diagnostics.record(target, state.kind, progress.map(ended -> ended.succeeded() ? "ended" : "failed").orElse("forgotten"),
                progress.map(Progress::code).orElse("request_not_found"));
        if (state.takenUp) {
            state.lastDone = state.doing + ": over"; // Someone else's errand: this player is told nothing.
        } else if (progress.isEmpty() || progress.orElseThrow().succeeded()) {
            state.lastDone = state.doing + ": done";
            if (stays) {
                notice.accept(target.playerId(), target.residentName() + " is no longer " + state.doing.replace("them", "you") + ".");
            } else if (state.kind == Kind.FIGHT && progress.isPresent()) {
                // The player asked for the fight and is told how it ended, in Villagers' own code's words.
                notice.accept(target.playerId(), target.residentName() + " finished " + state.doing + " ("
                        + ActionMenu.why(progress.orElseThrow().code()) + ").");
            }
        } else {
            String why = ActionMenu.why(progress.orElseThrow().code());
            state.lastDone = state.doing + ": stopped, " + why;
            notice.accept(target.playerId(), target.residentName() + " stopped " + state.doing.replace("them", "you")
                    + " (" + why + ").");
        }
        state.requestId = null;
    }

    /** Correlates a one-way gift to its owner offer, request and confirmed exchange or original-owner ground pickup. */
    private void refreshGift(ResidentActionPort provider, DialogueTarget target, State state) {
        var offer = state.gift;
        if (!sameParties(offer.ask(), target)) { return; }
        Optional<ResidentActionPort.Approval> observed;
        try {
            observed = provider.approval(offer);
        } catch (RuntimeException | LinkageError unavailable) { return; }
        if (observed.isEmpty()) { return; }
        var result = observed.orElseThrow();
        if (!offer.id().equals(result.offerId()) || result.requestId().filter(state.requestId::equals).isEmpty()) { return; }
        if (result.state() != ResidentActionPort.ApprovalState.REVIEW_REQUIRED
                && result.progress().filter(Progress::ended).isEmpty()) { return; }
        boolean delivered = result.groundGiftCompleted() || result.paymentCompleted() && result.progress().filter(done -> done.succeeded()
                && done.code().equals("exchange_completed")).isPresent();
        state.requestId = null;
        state.gift = null;
        state.lastDone = delivered ? "you received this player's agreed gift" : "the gift delivery was not confirmed";
        diagnostics.record(target, Kind.TAKE, delivered ? "ended" : "unconfirmed",
                result.progress().map(Progress::code).orElse(result.code()));
        if (delivered) {
            state.deliveredGift = new GiftRequestWords.Delivery(offer.ask(), result.groundGiftCompleted());
            giftReply.accept(target, GiftRequestWords.thanks(offer.ask().playerGives()));
        }
    }

    private void refuse(DialogueTarget target, String reason) {
        notice.accept(target.playerId(), target.residentName() + " could not do that: " + reason + ".");
    }

    private Optional<ResidentActionPort> provider() {
        try {
            return Objects.requireNonNull(port.get(), "port");
        } catch (RuntimeException | LinkageError failure) {
            return Optional.empty();
        }
    }

    /** What an offer asks of the player, for the line that asks their consent. */
    static String terms(Ask ask) {
        String wants = items(ask.playerGives());
        if (ask.kind() == Kind.PLANT) {
            Stack plant = ask.residentGives().getFirst();
            boolean own = ask.playerGives().equals(List.of(plant));
            return "offers to plant " + (own ? "your " : "") + items(List.of(plant)) + " where you were looking"
                    + (own ? "" : ", for " + wants);
        }
        if (ask.kind() == Kind.PLACE_BLOCKS) {
            return "offers to place your " + wants + " in a line from where you were looking, the way you faced";
        }
        if (ask.kind() == Kind.HIRE) {
            return "offers to work as your " + ask.place().orElse("hand") + " for " + ask.minutes()
                    + (ask.minutes() == 1 ? " minute" : " minutes") + ", for " + wants;
        }
        return ask.residentGives().isEmpty() ? "asks you for " + wants
                : (ask.kind() == Kind.CRAFT_TO_ORDER ? "offers to make " : "offers ") + items(ask.residentGives()) + " for " + wants;
    }

    /** A request still running when its conversation ended. */
    private record Errand(DialogueTarget target, Kind kind, UUID requestId) {
    }

    /** One player's conversation: the request in progress, the last outcome and a waiting offer. */
    private static final class State {
        private UUID requestId;
        private Kind kind;
        private String doing;
        private String lastDone;
        private ResidentActionPort.ApprovalOffer gift;
        private ResidentActionPort.ApprovalOffer playerDeclinedGift;
        private GiftRequestWords.Delivery deliveredGift;
        /** The running request began in an earlier talk and was found still going when this one opened. */
        private boolean takenUp;

        private boolean running() {
            return requestId != null;
        }
    }
}
