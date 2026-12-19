package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.CharacterMemoryRepository;
import ai.epic.minds.memory.NameKey;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Carries one player line from the moment its conversation is ready to answer it to its
 * published reply: the wait for the resident, recall, the prompt, generation and publication.
 *
 * <p>{@link PlayerDialogueService} owns which conversations are open and whose line is next; it
 * hands a turn to {@link #begin} when that turn becomes the one its {@link Gathering} is
 * answering, and calls {@link #awaitResident} from its sweep while the turn waits for the resident
 * to stop. Everything here runs under the service's monitor, which this owner takes on the
 * service itself, and reaches the service for what only it can decide: whether a turn is still
 * live, finishing one, releasing one so the next can run, and retiring a session. Asynchronous
 * recall and generation callbacks return through the supplied dispatcher before reading Paper or
 * Villagers.
 *
 * <p>The first turn of a conversation waits as {@link HoldWait} decides while a granted hold is
 * not yet in force; a turn that waited is then admitted within hearing, since the resident heard
 * the line before its work carried it on. After recall the participants are recaptured and the
 * turn's listeners are read: {@link TurnKnowledge} makes the prompt for exactly those ears, and
 * the reply is published to them and nobody who came later. A model reply that {@link ReplyGuard}
 * finds speaking as software is never published, and one whose words state a price the code
 * fixes this turn is said with the code's figure, or without that sentence ({@link StatedPrices}),
 * each mend logged by {@link ConversationActions}. Spoken carried-stock offers use the captured and current
 * owner sale quantities before publication ({@link SpokenTradeStock}). Explicit barter directions survive through prompt and publication. A published turn joins the gathering's shared
 * turns, shared only with participants sent both private lines, and, when a model wrote it, the speaking player's turns awaiting memory; its proposed
 * action is handed to {@link ConversationActions} only after the reply was shown, with whom the
 * resident offered to tell of for pay in that turn, and the prompt is told whom the player has
 * already paid it to hear of ({@link PaidTalk}); a farewell then
 * ends that player's part in the conversation. When a visitor has finished an account after repeated questions,
 * {@link ConversationPacing} may preserve the resident’s acknowledgment and end the private reply.
 * A native gift window may open only after publication of that same speaker's authorized direct
 * turn. Owner capability, original turn and player focus are checked separately from paid consent.
 * Failures end the turn with a bounded code, never
 * provider exception text.
 */
final class DialogueTurns {
    /** A stable outcome code, as the provider and the spend caps report them, safe to show and log. */
    private static final Pattern CODE = Pattern.compile("(?:spend|model)_[a-z0-9_]{1,56}");

    private final PlayerDialogueService service;
    private final ActorMindService minds;
    private final PlayerDialoguePort port;
    private final DialogueEvidence evidence;
    private final TurnKnowledge knowledge;
    private final ConversationActions actions;
    private final Consumer<Runnable> dispatchMain;
    private final BooleanSupplier serverThread;
    private final Clock clock;

    DialogueTurns(PlayerDialogueService service, ActorMindService minds, PlayerDialoguePort port,
                  DialogueEvidence evidence, TurnKnowledge knowledge, ConversationActions actions,
                  Consumer<Runnable> dispatchMain, BooleanSupplier serverThread, Clock clock) {
        this.service = Objects.requireNonNull(service, "service");
        this.minds = Objects.requireNonNull(minds, "minds");
        this.port = Objects.requireNonNull(port, "port");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.knowledge = Objects.requireNonNull(knowledge, "knowledge");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.dispatchMain = Objects.requireNonNull(dispatchMain, "dispatchMain");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Starts answering a turn that has just become its gathering's own: at once, or once the resident has stopped. */
    void begin(DialogueSession.Turn turn) {
        synchronized (service) {
            if (turn.session.gathering.settled) {
                start(turn);
            } else {
                turn.wait = new HoldWait(); // The resident may still be finishing a task it cannot put down.
                awaitResident(turn, 0);
            }
        }
    }

    /**
     * Starts a waiting turn once its resident has stopped for the conversation, or ends it when
     * the resident does not come free. Called when the turn begins and at each sweep while it
     * waits.
     */
    void awaitResident(DialogueSession.Turn turn, int elapsedTicks) {
        synchronized (service) {
            if (!service.active(turn) || turn.wait == null) {
                return;
            }
            DialogueSession session = turn.session;
            ResidentHoldPort.Standing standing;
            if (turn.firstWord) {
                var actual = session.hold.invitationStanding();
                if (actual.isEmpty() || session.hold.leaving().isPresent()) {
                    service.retire(session, "first_word_hold_lost", null);
                    return;
                }
                standing = actual.orElseThrow().effective() ? ResidentHoldPort.Standing.EFFECTIVE
                        : ResidentHoldPort.Standing.pending("awaiting_greeting_hold");
            } else {
                standing = session.hold.standing();
            }
            switch (turn.wait.advance(standing, elapsedTicks)) {
                case PROCEED -> {
                    turn.heardFromAfar = turn.wait.everWaited();
                    turn.wait = null;
                    session.gathering.settled = true;
                    start(turn);
                }
                case GIVE_UP -> {
                    service.finish(turn, outcome("dialogue_resident_busy"));
                    service.retire(session, "resident_busy", null);
                }
                case TELL, WAIT -> {
                    // The sweep looks again within a second.
                }
            }
        }
    }

    /**
     * Recalls the character's memories for a turn whose resident is there to answer: the newest
     * of them, all it keeps of the player being answered, however long ago they last spoke, and
     * what it keeps of whoever the line may be asking after by name ({@link NameKey#heardIn}).
     */
    private void start(DialogueSession.Turn turn) {
        try {
            Set<UUID> with = new LinkedHashSet<>();
            with.add(turn.session.target.playerId());
            if (!turn.unasked) { // A stage direction asks after nobody.
                with.addAll(NameKey.heardIn(turn.input, CharacterMemoryRepository.MAX_WITH - 1));
            }
            CompletableFuture<List<ActorMemoryEntry>> recall = Objects.requireNonNull(
                    minds.recall(turn.session.binding, TurnMemories.CANDIDATES, with));
            CompletableFuture<Boolean> paidReady = turn.firstWord ? CompletableFuture.completedFuture(false)
                    : actions.paidTalkReady(turn.session.target)
                    .handle((ready, failure) -> failure == null && Boolean.TRUE.equals(ready));
            var prepared = recall.thenCombine(paidReady, (memories, ready) -> new Recalled(memories, ready));
            turn.owned = recall; // Preserve cancellation ownership of the actual storage recall, not its combined view.
            prepared.whenComplete((data, failure) -> dispatch(turn, () -> {
                turn.paidTalkReady = data != null && data.paidReady();
                recalled(turn, data == null ? null : data.memories(), failure);
            }));
        } catch (RuntimeException failure) {
            service.finish(turn, outcome("dialogue_recall_unavailable"));
        }
    }

    private record Recalled(List<ActorMemoryEntry> memories, boolean paidReady) { }

    private void recalled(DialogueSession.Turn turn, List<ActorMemoryEntry> memories, Throwable failure) {
        synchronized (service) {
            if (!service.active(turn)) {
                return;
            }
            if (failure != null || memories == null) {
                service.finish(turn, outcome("dialogue_recall_unavailable"));
                return;
            }
            DialogueSession session = turn.session;
            if (!service.encounterCurrent(session)) { return; }
            Optional<VillagerMindContext> resident = evidence.resident(session);
            if (!session.target.equals(turn.heardFromAfar ? evidence.captureHeard(session.target)
                    : evidence.capture(session.target.playerId(), session.target.entityId(), true))
                    || resident.isEmpty()) {
                service.retireIfStale(session);
                service.finish(turn, outcome("dialogue_target_changed"));
                return;
            }
            try {
                Optional<ActionMenu> menu;
                try {
                    menu = turn.firstWord ? Optional.empty() : Objects.requireNonNull(actions.menu(session.target), "menu");
                } catch (RuntimeException failureToOffer) {
                    menu = Optional.empty(); // The resident still talks; it is offered nothing to do this turn.
                }
                turn.visitorCrouching = port.seesPlayerCrouching(session.target);
                turn.participants = service.participants(session);
                turn.listeners = evidence.listeners(session.target); // The reply is composed for these ears only.
                turn.giftWindow = session.explicitlyOpened && !turn.unasked
                        && GiftOpeningPolicy.explicit(turn.input, session.target.residentName()) && actions.giftAvailable(session.target);
                if (!turn.unasked && !turn.farewell) {
                    turn.barter = BarterDirection.from(turn.input, port::isItem);
                    if (turn.barter.isEmpty()) {
                        turn.barter = session.lastBarter.flatMap(previous -> previous.continueFor(turn.listeners, turn.input, port::isItem));
                    }
                }
                session.lastBarter = Optional.empty();
                if (turn.barter.isEmpty() && session.explicitlyOpened && !turn.unasked && !turn.farewell && menu.filter(ActionMenu::takes).isPresent()) {
                    turn.foodInvitation = FoodGiftInvitation.from(turn.input, port::isFoodItem);
                    turn.offeredFood = FreeFoodShare.offered(turn.input, port::isFoodItem)
                            .or(() -> FreeFoodShare.clarified(session.foodQuestion, turn.input));
                }
                session.foodQuestion = null;
                turn.menu = menu; // Publication must revalidate this price authority after generation.
                CompletableFuture<LanguageModelResult> generated = Objects.requireNonNull(minds.generateDialogue(
                        session.binding, knowledge.prompt(session, turn, resident.orElseThrow(), memories, menu,
                                clock.instant())));
                turn.owned = generated;
                generated.whenComplete((result, error) -> dispatch(turn, () -> generated(turn, result, error)));
            } catch (RuntimeException failureToGenerate) {
                service.finish(turn, outcome("dialogue_generation_unavailable"));
            }
        }
    }

    private void generated(DialogueSession.Turn turn, LanguageModelResult result, Throwable failure) {
        synchronized (service) {
            if (!service.active(turn)) {
                return;
            }
            if (failure != null || result == null || !turn.id.equals(result.requestId())
                    || !turn.session.binding.actorId().equals(result.actorId())
                    || result.intent() != LanguageModelRequest.Intent.DIALOGUE
                    || (result.status() != LanguageModelResult.Status.COMPLETED
                    && result.status() != LanguageModelResult.Status.BUSY_FALLBACK)) {
                service.finish(turn, outcome(failure == null && result != null
                        && result.status() == LanguageModelResult.Status.UNAVAILABLE
                        && CODE.matcher(result.reason()).matches() ? result.reason() : "dialogue_generation_unavailable"));
                return;
            }
            DialogueSession session = turn.session;
            if (!service.encounterCurrent(session)) { return; }
            if (evidence.resident(session).isEmpty()) {
                service.retireIfStale(session);
                service.finish(turn, outcome("dialogue_resident_changed"));
                return;
            }
            if (result.status() == LanguageModelResult.Status.COMPLETED
                    && ReplyGuard.violation(result.text(), turn.input).isPresent()) {
                service.finish(turn, outcome("dialogue_reply_out_of_character"));
                return;
            }
            String text = result.text();
            var action = result.action();
            Optional<ResidentActionPort.Stack> declinedGift = Optional.empty();
            if (result.status() == LanguageModelResult.Status.COMPLETED) {
                // A nearby visitor, nighttime and nearby hostiles say nothing about how the player arrived.
                if (!turn.unasked || FirstWords.CAME_UP.equals(turn.input)
                        || FirstWords.NIGHT.equals(turn.input) || FirstWords.DANGER.equals(turn.input)) {
                    String grounded = VisitorApproach.grounded(text, turn.unasked ? "" : turn.input, turn.visitorCrouching);
                    if (grounded.isEmpty() || (!grounded.equals(text) && action.isPresent())) {
                        service.finish(turn, outcome("dialogue_approach_unconfirmed"));
                        return;
                    }
                    text = grounded;
                }
                if (turn.barter.isPresent()) {
                    var checked = turn.barter.orElseThrow().checked(text, action);
                    text = checked.words();
                    action = checked.action();
                }
                Set<ActionMenu.PriceFamily> used = new java.util.HashSet<>(
                        StatedPrices.ownerPricesUsed(text, session.forPay, turn.menu, action));
                MovementWording.Claims movement = MovementWording.inspect(text);
                if (movement.unqualified()) {
                    // Already charged by inference; never rewrite/retry or turn an offer into a path certificate.
                    service.finish(turn, outcome("dialogue_movement_unconfirmed"));
                    return;
                }
                Optional<ActionMenu> current = turn.menu;
                String modelKind = action.map(ai.epic.minds.llm.ProposedAction::action).orElse("none");
                boolean omittedShare = action.isEmpty() || action.filter(proposal -> proposal.action().equals("take")
                        && proposal.asks().isEmpty() && proposal.gives().isEmpty() && proposal.target().isEmpty()
                        && proposal.place().isEmpty()).isPresent();
                var explicitFood = turn.offeredFood;
                var modelTerms = action;
                boolean recoveredShare = false;
                if (omittedShare && explicitFood.isPresent()
                        && !actions.awaitingGift(session.target) && turn.menu.filter(ActionMenu::takes).isPresent()) {
                    var terms = explicitFood.orElseThrow();
                    var share = FreeFoodShare.proposed(terms, text);
                    if (share.isEmpty()) { share = terms.assentToExactShare(text); }
                    if (share.isPresent()) {
                        recoveredShare = true;
                        action = share;
                    }
                }
                if (action.isEmpty() && turn.giftWindow) {
                    // The player's own line stated a gift and the owner offers its window (
                    // open it rather than ask about a trade). Opening moves nothing; afterGift revalidates.
                    action = Optional.of(new ai.epic.minds.llm.ProposedAction(
                            ai.epic.minds.llm.ProposedAction.OPEN_GIFT, "", "", List.of(), List.of()));
                }
                boolean gift = action.filter(proposal -> GiftRequestWords.namedGift(proposal, session.forPay)).isPresent();
                boolean invitation = turn.foodInvitation.isPresent() && !actions.awaitingGift(session.target)
                        && (action.isEmpty() || turn.foodInvitation.orElseThrow().oneSidedRequest(action.orElseThrow()));
                var stockClaims = action.isEmpty() ? SpokenTradeStock.claims(turn.input, text, port::isItem)
                        : List.<SpokenTradeStock.Claim>of();
                var unbackedBid = action.isEmpty() ? StatedPrices.unbackedBid(text, turn.menu) : Optional.<String>empty();
                if (unbackedBid.isPresent() || !stockClaims.isEmpty() || !used.isEmpty() || movement.needsCurrentMenu() || gift || invitation) {
                    try {
                        current = Objects.requireNonNull(actions.menu(session.target), "current menu");
                    } catch (RuntimeException | LinkageError unavailable) {
                        current = Optional.empty();
                    }
                }
                if (movement.refused(current, action)) {
                    service.finish(turn, outcome("dialogue_movement_unconfirmed"));
                    return;
                }
                if (!turn.unasked && !turn.farewell) {
                    if ((explicitFood.isPresent() || GiftRequestWords.newOffer(turn.input))
                            && !GiftRequestWords.handoverFollowup(turn.input, actions.deliveredGift(session.target)
                                    .map(GiftRequestWords.Delivery::items).orElseGet(List::of))) {
                        actions.forgetGiftOutcome(session.target);
                    }
                    var request = GiftRequestWords.checked(turn.input, text, action, gift, turn.menu, current,
                            actions.awaitingGift(session.target), () -> actions.actionableGift(session.target),
                            actions.deliveredGift(session.target), session.declinedGift,
                            actions.playerDeclinedGift(session.target), explicitFood, port::isItem);
                    if (invitation) {
                        request = turn.foodInvitation.orElseThrow().request(action, text, turn.menu, current, request);
                    }
                    if (request.reason().equals("resident_declined")) {
                        declinedGift = explicitFood.map(food -> new ResidentActionPort.Stack(food.key(), food.share()));
                    }
                    if (invitation || gift || explicitFood.isPresent() || GiftRequestWords.newOffer(turn.input)) {
                        String source = invitation ? "food_invitation" : recoveredShare ? "same_turn_food" : gift ? "structured" : "none";
                        String outcome = request.action().isPresent() ? "proposed" : gift ? "withheld"
                                : request.words().equals(text) ? "no_request" : "clarified";
                        actions.diagnostics.giftNegotiation(session.target, modelKind, source, outcome, request.reason(),
                                modelTerms, explicitFood, turn.menu, current);
                    }
                    actions.diagnostics.reworded(session.target, "gift_words", request.reason(), text, request.words());
                    text = request.words();
                    action = request.action();
                }
                if (action.isEmpty() && unbackedBid.isPresent()) {
                    String bid = StatedPrices.unbackedBid(text, current).orElse("We'd have to settle an exact trade first.");
                    actions.diagnostics.reworded(session.target, "unbacked_bid", "no_action", text, bid);
                    text = bid;
                }
                if (action.isEmpty()) {
                    var offer = UnbackedGoodsOffer.sentence(text, port::isItem);
                    if (offer.isPresent()) {
                        String honest = text.replace(offer.orElseThrow(), UnbackedGoodsOffer.HONEST).strip();
                        actions.diagnostics.reworded(session.target, "unbacked_goods_offer", "no_action", text, honest);
                        text = honest;
                    }
                }
                for (var claim : stockClaims) {
                    if (!claim.supported(turn.menu) || !claim.supported(current)) {
                        text = text.replace(claim.sentence(), "").strip();
                        action = Optional.empty();
                    }
                }
                if (text.isEmpty() && !stockClaims.isEmpty()) {
                    text = "I can't offer that from what I have to spare.";
                }
                if (action.isPresent() && turn.menu.isPresent() && current.isPresent()) {
                    // The visitor's exact listed bill is what is proposed, not another amount or the wrong stock.
                    var listing = MerchantSale.requestedListing(turn.input, text, action.orElseThrow(),
                            turn.menu.orElseThrow(), current.orElseThrow());
                    if (listing.isPresent()) {
                        action = listing;
                        text = MerchantSale.listingWords(listing.orElseThrow());
                        used.add(listing.orElseThrow().action().equals("trade")
                                ? ActionMenu.PriceFamily.TRADE : ActionMenu.PriceFamily.STORE);
                    }
                }
                boolean proposesTrade = action.filter(proposed -> proposed.action().equals("trade")).isPresent();
                if (proposesTrade && (turn.menu.filter(ActionMenu::carriedMerchant).isEmpty()
                        || current.filter(ActionMenu::carriedMerchant).isEmpty())) {
                    service.finish(turn, outcome("dialogue_merchant_unavailable"));
                    return;
                }
                if (!ActionMenu.samePrices(turn.menu, current, used)) {
                    // Never publish a price composed under stale units/standing or a lost owner read.
                    // The paid result is not retried or replaced with canned dialogue.
                    service.finish(turn, outcome("dialogue_prices_changed"));
                    return;
                }
                boolean proposesStore = action.filter(proposed -> proposed.action().equals("sell_from_store")).isPresent();
                if (proposesStore && (turn.menu.filter(ActionMenu::storeMerchant).isEmpty()
                        || current.filter(ActionMenu::storeMerchant).isEmpty())) {
                    service.finish(turn, outcome("dialogue_merchant_unavailable"));
                    return;
                }
                boolean ownerTermsOnly = false;
                if (proposesTrade || proposesStore) {
                    ActionMenu menu = current.orElseThrow();
                    var sale = MerchantSale.checked(turn.input, text, action.orElseThrow(), menu);
                    if (sale.words().isEmpty()) {
                        actions.diagnostics.unconfirmedTerms(session.target, action.orElseThrow());
                        service.finish(turn, outcome("dialogue_merchant_terms_unconfirmed"));
                        return;
                    }
                    if (!port.permitted(session.target.playerId()) || !session.target.equals(
                            evidence.capture(session.target.playerId(), session.target.entityId(), true))) {
                        service.finish(turn, outcome("dialogue_publication_rejected"));
                        return;
                    }
                    Optional<String> refusedBill = Optional.empty();
                    if (sale.judge().isPresent()
                            && !(menu.resolve(sale.judge().orElseThrow()) instanceof ActionMenu.Resolution.Request)) {
                        // A half-formed barter: fill its empty side from the player's words and the resident's
                        // goods, and let Villagers set the count.
                        var completed = BillCompletion.complete(sale.judge().orElseThrow(), playerLines(session, turn),
                                menu, port::isItem);
                        if (completed.isPresent()) {
                            refusedBill = actions.completedBill(session.target, menu, completed.orElseThrow());
                        }
                    }
                    if (refusedBill.isEmpty() && sale.judge().isPresent()) {
                        refusedBill = actions.refusedMerchantBill(session.target, menu, sale.judge().orElseThrow());
                    }
                    if (refusedBill.isPresent()) {
                        // The owner refused the bill. Villager chat carries no system notices, so the resident says so
                        // itself in plain words: on the test server such a turn left the visitor with silence three times
                        // (2026-11-22). It names the owner's counter-terms when the owner gave any, in the owner's
                        // counts, and nothing opens; their original terms can still be corrected.
                        session.lastBarter = turn.barter.map(inquiry -> inquiry.published("", Set.of(session.target.playerId())));
                        ownerTermsOnly = true;
                        text = refusedBill.orElseThrow();
                        action = Optional.empty();
                    } else {
                        if (turn.barter.isPresent()) {
                            sale = turn.barter.orElseThrow().judged(sale);
                        }
                        if (sale.action().isEmpty() && sale.judge().isPresent()) {
                            actions.diagnostics.counteredTerms(session.target, action.orElseThrow(), MerchantSale.listing(action.orElseThrow(), menu));
                        }
                        ownerTermsOnly = sale.ownerTermsOnly();
                        text = sale.words();
                        action = sale.action();
                    }
                }
                // A price the code fixes is said as the code's figure, or the sentence is not said.
                if (!ownerTermsOnly) {
                    StatedPrices.Checked checked = StatedPrices.checked(text, turn.input, session.forPay, current);
                    checked.corrections().forEach(correction -> actions.diagnostics.misstated(session.target, correction));
                    if (checked.text().isEmpty()) {
                        service.finish(turn, outcome("dialogue_reply_out_of_character"));
                        return;
                    }
                    text = checked.text().orElseThrow();
                }
            }
            if (action.filter(a -> a.action().equals("trade") || a.action().equals("sell_from_store")).isPresent()) {
                text = SpokenMerchantBill.checked(text, action.orElseThrow());
            }
            if (action.isEmpty() && result.status() == LanguageModelResult.Status.COMPLETED) {
                String discussed = ResidentTradeSpeech.discussed(turn.input, text);
                actions.diagnostics.reworded(session.target, "trade_speech", "no_action", text, discussed);
                text = discussed;
            }
            if (result.status() == LanguageModelResult.Status.COMPLETED) {
                String thanked = ThanksForGoods.checked(text, session.receivedFromPlayer,
                        actions.deliveredGift(session.target).map(GiftRequestWords.Delivery::items).orElseGet(List::of),
                        port::isItem);
                actions.diagnostics.reworded(session.target, "thanks_for_goods", "not_received", text, thanked);
                text = thanked;
            }
            boolean normal = result.status() == LanguageModelResult.Status.COMPLETED;
            boolean canEndDirectReply = normal && session.explicitlyOpened && !turn.unasked && !turn.farewell
                    && action.isEmpty() && session.afterReply == null && session.openPromises.isEmpty()
                    && !turn.input.contains("?") && !actions.hasUnfinishedAction(session.target);
            if (canEndDirectReply) {
                text = ConversationPacing.finishAccount(session.gathering.historyFor(session.target.playerId(), turn.listeners),
                        session.target.playerId(), turn.input, text);
            }
            Set<UUID> sharedTurn = new LinkedHashSet<>();
            try {
                PublishedDialogue.requireText(text, PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS, "residentText");
                if (turn.firstWord && !session.hold.keepsInvitation()) {
                    service.retire(session, "first_word_hold_lost", null);
                    return;
                }
                Set<UUID> participants = new LinkedHashSet<>(turn.participants);
                participants.retainAll(service.participants(session));
                // Addressing a player sends them this line. Only explicit admission captures their chat.
                participants.add(session.target.playerId());
                if (!port.publish(session.target, text, turn.listeners, turn.firstWord
                        ? Set.of(session.target.playerId()) : Set.copyOf(participants), sharedTurn::add)) {
                    service.finish(turn, outcome("dialogue_publication_rejected"));
                    return;
                }
            } catch (RuntimeException failureToPublish) {
                service.finish(turn, outcome("dialogue_publication_rejected"));
                return;
            }
            String provenance = !normal ? "busy_fallback" : result.text().equals(text) ? "model" : "adjusted";
            service.transcript.line(session, turn, "resident", provenance, text);
            if (normal && !turn.unasked && (turn.offeredFood.isPresent() || GiftRequestWords.newOffer(turn.input))) {
                session.declinedGift = declinedGift;
            }
            if (normal && action.isEmpty() && !actions.awaitingGift(session.target) && FreeFoodShare.asksQuantity(text)) {
                session.foodQuestion = turn.offeredFood.orElse(null);
            }
            PublishedDialogue receipt = new PublishedDialogue(turn.id, session.target.actorId(),
                    session.target.characterId(), session.target.playerId(), session.target.playerName(),
                    turn.input, text, clock.instant(), !turn.unasked);
            PublishedPlayerMeetings.record(minds.detached(), receipt, () -> port.permitted(receipt.playerId()));
            sharedTurn.retainAll(turn.inputRecipients);
            session.gathering.remember(receipt, sharedTurn, turn.barter.isPresent());
            if (normal && turn.barter.isPresent()) {
                sharedTurn.add(session.target.playerId());
                session.lastBarter = Optional.of(turn.barter.orElseThrow().published(text, sharedTurn));
            }
            session.idleTicks = 0;
            session.approachTicks = turn.heardFromAfar ? PlayerDialogueService.APPROACH_GRACE_TICKS : 0;
            boolean residentGoodbye = canEndDirectReply && !text.contains("?")
                    && ConversationFarewell.isFarewell(text, session.knownAs.orElse(session.target.playerName()));
            service.release(turn);
            if (normal) {
                session.keepForMemory(receipt); // A canned busy line is never remembered.
            }
            turn.result.complete(new DialogueTurnResult(normal ? DialogueTurnResult.Status.PUBLISHED
                    : DialogueTurnResult.Status.BUSY_FALLBACK, normal ? "dialogue_published" : result.reason(),
                    Optional.of(receipt)));
            if (normal && !turn.firstWord) {
                // Only after publication; the action owner records none/proposed/failed without reply text.
                var gift = action.filter(proposed -> proposed.action().equals(ai.epic.minds.llm.ProposedAction.OPEN_GIFT));
                if (gift.isPresent()) {
                    var proposal = gift.orElseThrow();
                    boolean emptyRequest = proposal.gives().isEmpty() && proposal.asks().isEmpty()
                            && proposal.place().isEmpty() && proposal.target().isEmpty();
                    List<PublishedDialogue> history = session.history();
                    Optional<UUID> currentTurn = history.isEmpty() ? Optional.empty() : Optional.of(history.getLast().turnId());
                    boolean sameTurn = turn.giftWindow && emptyRequest && session.pending == null
                            && service.chatFocus(session.target.playerId()).orElse(null) == session
                            && GiftOpeningPolicy.from(receipt, session.target).filter(intent -> intent.mayOpenFor(
                                    session.target.playerId(), session.target, currentTurn)).isPresent();
                    actions.afterGift(session.target, sameTurn);
                } else {
                    var groundGift = session.explicitlyOpened && !turn.unasked
                            ? GiftRequestWords.offeredForDrop(turn.input, action, turn.offeredFood) : Optional.<ResidentActionPort.Stack>empty();
                    actions.afterReply(session.target, action, session.forPay, groundGift);
                }
            }
            if (turn.farewell) {
                service.retire(session, service.farewellSpoken(turn), null);
            } else if (residentGoodbye && session.pending == null && service.isOpen(session)) {
                service.retire(session, "resident_goodbye", null);
            } else if (ConversationMemoryWriter.dueFor(session.unrememberedTurns(), session.unrememberedCharacters())
                    && (session.unrememberedCharacters() >= ConversationMemoryWriter.MAX_CHARACTERS
                    || service.pacingStep(session.target.playerId()) < ai.epic.minds.runtime.budget.SpendPacing.MEMORY)) {
                // A long talk is remembered in stretches, so each request fits its bound; pacing's memory
                // step waits for the bound alone, not the turn count.
                service.remember(session);
            }
        }
    }

    /** The player's own lines in this talk that they spoke or heard, newest first, the current line first. */
    private static List<String> playerLines(DialogueSession session, DialogueSession.Turn turn) {
        List<String> lines = new java.util.ArrayList<>();
        lines.add(turn.input);
        List<PublishedDialogue> history = session.gathering.historyFor(session.target.playerId(), turn.listeners);
        for (int i = history.size() - 1; i >= 0; i--) {
            PublishedDialogue said = history.get(i);
            if (said.playerSpoke() && said.playerId().equals(session.target.playerId())) {
                lines.add(said.playerLine());
            }
        }
        return List.copyOf(lines);
    }

    private void dispatch(DialogueSession.Turn turn, Runnable continuation) {
        synchronized (service) {
            if (!service.active(turn)) {
                return;
            }
        }
        try {
            dispatchMain.accept(() -> {
                if (!serverThread.getAsBoolean()) {
                    service.finish(turn, outcome("dialogue_dispatch_unavailable"));
                    return;
                }
                try {
                    continuation.run();
                } catch (RuntimeException failure) {
                    service.finish(turn, outcome("dialogue_continuation_unavailable"));
                }
            });
        } catch (RuntimeException unavailable) {
            service.finish(turn, outcome("dialogue_dispatch_unavailable"));
        }
    }

    private static DialogueTurnResult outcome(String reason) {
        return new DialogueTurnResult(DialogueTurnResult.Status.UNAVAILABLE, reason, Optional.empty());
    }
}
