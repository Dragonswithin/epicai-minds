package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.PaidTalkOfferStore;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Owns the native click lifetime, reads the displayed gift terms while Villagers keeps them open, and reports the original outcome to the current conversation.
 *
 * <p>Every outcome is a bounded code-authored line handed to {@code notice}, which the plugin writes to the operator log
 * (villager chat carries no system notices). When the owner refuses an offer the player had agreed to, the resident also says
 * so in one plain line through {@link #spokenOutcomes}, so a player who agreed without the goods is not left with silence
 * (the test server, 2026-11-23); only the owner's {@code player_lacks_items} is named, and nothing moves.
 */
public final class ConversationApprovals implements AutoCloseable {
    @FunctionalInterface public interface Accepted { void accepted(DialogueTarget target, ResidentActionPort.ApprovalOffer original,
            ResidentActionPort.Answer answer, boolean freeGift); }
    private final Supplier<Optional<ResidentActionPort>> provider;
    private final PlayerApprovalDisplay display;
    private final PaidTalkRecovery paid;
    private final Function<DialogueTarget, BooleanSupplier> scope;
    private final Consumer<Runnable> dispatch;
    private final BiConsumer<UUID, String> notice;
    private final Clock clock;
    private final Map<UUID, Pending> waiting = new HashMap<>();
    private final Map<UUID, GiftCheck> checking = new HashMap<>();
    private Accepted accepted;
    private BiConsumer<DialogueTarget, ResidentActionPort.ApprovalOffer> declinedGift;
    private BiConsumer<DialogueTarget, String> spoken = (target, text) -> { };
    private boolean closed;

    public ConversationApprovals(Supplier<Optional<ResidentActionPort>> provider, PlayerApprovalDisplay display,
            PaidTalkRecovery paid, Function<DialogueTarget, BooleanSupplier> scope, Consumer<Runnable> dispatch,
            BiConsumer<UUID, String> notice, Clock clock) {
        this.provider = Objects.requireNonNull(provider); this.display = Objects.requireNonNull(display);
        this.paid = Objects.requireNonNull(paid); this.scope = Objects.requireNonNull(scope);
        this.dispatch = Objects.requireNonNull(dispatch); this.notice = Objects.requireNonNull(notice);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Bound once during composition, before any owner offer is prepared. */
    public void accepted(Accepted listener) {
        bindResults(listener, (target, offer) -> { });
    }

    /** Where the resident's own line about a refused agreed offer goes; bound once during composition. */
    public void spokenOutcomes(BiConsumer<DialogueTarget, String> sink) {
        spoken = Objects.requireNonNull(sink);
    }

    /** A declined one-way gift is reported only after its exact owner decision in the original session. */
    void bindResults(Accepted listener, BiConsumer<DialogueTarget, ResidentActionPort.ApprovalOffer> declinedGift) {
        if (accepted != null) { throw new IllegalStateException("Approval admission already has an owner."); }
        accepted = Objects.requireNonNull(listener);
        this.declinedGift = Objects.requireNonNull(declinedGift);
    }

    public CompletableFuture<Boolean> ready(DialogueTarget target) { return paid.ready(target); }

    public void prepare(DialogueTarget target, ResidentActionPort.Ask ask, Optional<PaidTalk.Offer> information) {
        prepare(target, ask, information, false);
    }

    void prepare(DialogueTarget target, ResidentActionPort.Ask ask, Optional<PaidTalk.Offer> information, boolean offeredForDrop) {
        if (closed || !current(target)) { return; }
        checking.remove(target.playerId());
        if (!waiting.containsKey(target.playerId()) && waiting.size() + checking.size() >= AgreementButtons.MAX_PENDING) {
            tell(target, "Too many approvals are pending; nothing was submitted."); return;
        }
        if (ask.kind() == ResidentActionPort.Kind.TRADE || ask.kind() == ResidentActionPort.Kind.SELL_FROM_STORE) {
            tell(target, "Goods trades need the merchant window, which is not available yet."); return;
        }
        boolean freeGift = offeredForDrop && information.isEmpty() && ask.kind() == ResidentActionPort.Kind.TAKE
                && !ask.playerGives().isEmpty() && ask.residentGives().isEmpty();
        if (freeGift) {
            // Ground admission can happen without a later frontend click. Finish the existing
            // paid-record check before asking Villagers to make that physical route available.
            var check = new GiftCheck(target, scope.apply(target), clock.instant());
            checking.put(target.playerId(), check);
            paid.ready(target).whenComplete((ready, failure) -> onMain(() -> {
                if (checking.get(target.playerId()) != check) { return; }
                checking.remove(target.playerId());
                if (!check.live(clock.instant())) { return; }
                if (failure != null || !Boolean.TRUE.equals(ready)) {
                    tell(target, "An earlier paid-information outcome is unresolved; no new payment was offered."); return;
                }
                prepareOwner(target, ask, information, true);
            }));
        } else { prepareOwner(target, ask, information, false); }
    }

    private void prepareOwner(DialogueTarget target, ResidentActionPort.Ask ask, Optional<PaidTalk.Offer> information,
                              boolean freeGift) {
        ResidentActionPort.PreparedApproval result;
        try { result = provider.get().map(owner -> freeGift ? owner.prepareGiftApproval(ask) : owner.prepareApproval(ask))
                .orElseGet(() -> ResidentActionPort.PreparedApproval.refused("unavailable")); }
        catch (RuntimeException | LinkageError unavailable) { result = ResidentActionPort.PreparedApproval.refused("approval_unavailable"); }
        if (result.offer().isEmpty()) { tell(target, target.residentName() + " could not offer that: " + ActionMenu.why(result.code()) + "."); return; }
        var ownerOffer = result.offer().orElseThrow();
        if (!ownerOffer.ask().equals(ask) || !clock.instant().isBefore(ownerOffer.expiresAt())) {
            tell(target, "That offer is no longer current."); return;
        }
        display.revoke(target.playerId());
        Pending pending = new Pending(target, ownerOffer, information, scope.apply(target), clock.instant(),
                freeGift && result.acceptsGroundGift());
        withdraw(waiting.put(target.playerId(), pending));
        if (information.isPresent()) {
            paid.prepare(ownerOffer, target, information.orElseThrow()).whenComplete((correlation, failure) -> onMain(() -> {
                if (!live(pending)) { return; }
                if (failure != null || correlation == null || correlation.isEmpty()) { refuse(pending, "The payment record is unavailable; no approval was shown."); return; }
                pending.correlation = correlation.orElseThrow(); show(pending);
            }));
        } else if (!freeGift && ask.kind() == ResidentActionPort.Kind.TAKE) {
            paid.ready(target).whenComplete((ready, failure) -> onMain(() -> {
                if (!live(pending)) { return; }
                if (failure != null || !Boolean.TRUE.equals(ready)) { refuse(pending, "An earlier paid-information outcome is unresolved; no new payment was offered."); return; }
                show(pending);
            }));
        } else { show(pending); }
    }

    private void show(Pending pending) {
        if (!live(pending)) { return; }
        var offer = new AgreementButtons.Offer(pending.owner.id(), pending.target, pending.owner.ask(),
                pending.owner.expiresAt(), pending.information, pending.groundOffer);
        if (!display.show(offer, original -> live(pending) && original.id().equals(pending.owner.id())
                && original.ask().equals(pending.owner.ask()), decision -> answer(pending, decision))) {
            refuse(pending, "The approval could not be shown; nothing was submitted.");
        } else {
            pending.shown = offer;
        }
    }

    private void answer(Pending pending, AgreementButtons.Decision decision) {
        if (!live(pending) || pending.clicked || !decision.offer().id().equals(pending.owner.id())
                || !decision.offer().target().equals(pending.target) || !decision.offer().ask().equals(pending.owner.ask())) { return; }
        pending.clicked = true;
        if (decision.agreed() && pending.correlation != null) {
            paid.begin(pending.correlation).whenComplete((claimed, failure) -> onMain(() -> {
                if (!live(pending)) { return; }
                if (failure != null || !Boolean.TRUE.equals(claimed)) { refuse(pending, "The payment record is unresolved; nothing was retried."); return; }
                decide(pending, true);
            }));
        } else { decide(pending, decision.agreed()); }
    }

    private void decide(Pending pending, boolean agreed) {
        if (!live(pending)) { return; }
        Optional<ResidentActionPort.Approval> result;
        try { result = provider.get().flatMap(owner -> owner.decideApproval(pending.owner, pending.target.playerId(), agreed)); }
        catch (RuntimeException | LinkageError unavailable) { result = Optional.empty(); }
        if (result.isEmpty()) { tell(pending.target, "The approval outcome is not confirmed; it will not be submitted again."); return; }
        observed(pending, result.orElseThrow());
    }

    private void observed(Pending pending, ResidentActionPort.Approval result) {
        if (!pending.owner.id().equals(result.offerId())) { return; }
        if (pending.correlation != null) {
            paid.observe(pending.correlation, result);
        }
        if (result.state() == ResidentActionPort.ApprovalState.REVIEW_REQUIRED) {
            refuse(pending, "That approval needs review; no payment or success is assumed."); return;
        }
        if (result.state() == ResidentActionPort.ApprovalState.SUBMITTED && result.requestId().isPresent()) {
            // A read of a previously completed gift may cross the display deadline. This only
            // adopts the owner's original operation; it cannot revive the click or submit another.
            boolean adopt = pending.freeGift() ? inScope(pending) : live(pending);
            if (adopt && accepted != null) {
                accepted.accepted(pending.target, pending.owner,
                        ResidentActionPort.Answer.accepted(result.requestId().orElseThrow(), result.code()), pending.freeGift());
            }
            if (waiting.remove(pending.target.playerId(), pending)) { display.revoke(pending.target.playerId()); }
        } else if (result.state() == ResidentActionPort.ApprovalState.DECLINED) {
            if (pending.freeGift() && result.requestId().isEmpty() && result.progress().isEmpty()
                    && declinedGift != null && waiting.get(pending.target.playerId()) == pending && inScope(pending)) {
                declinedGift.accept(pending.target, pending.owner);
            }
            refuse(pending, "You declined the offer.");
        } else if (result.state() == ResidentActionPort.ApprovalState.EXPIRED || result.state() == ResidentActionPort.ApprovalState.REFUSED) {
            boolean live = result.state() == ResidentActionPort.ApprovalState.REFUSED
                    && waiting.get(pending.target.playerId()) == pending && inScope(pending);
            refuse(pending, "That offer did not go ahead: " + ActionMenu.why(result.code()) + ".");
            if (live && !closed) {
                try { spoken.accept(pending.target, refusedLine(result.code())); }
                catch (RuntimeException | LinkageError unsaid) { /* The offer has ended whether or not it was said. */ }
            }
        }
    }

    /** The resident's plain line for an agreed offer its owner refused; nothing changed hands. */
    static String refusedLine(String code) {
        return "player_lacks_items".equals(code) ? "You don't seem to have that to hand, so nothing changed hands."
                : "That didn't go through, so nothing changed hands.";
    }

    /** Read-only resolution of an unknown decision; never call decide twice. */
    public void sweep(DialogueTarget target) {
        Pending pending = waiting.get(target.playerId());
        if (pending == null) { return; }
        if (!current(target)) { end(target); return; }
        try {
            provider.get().flatMap(owner -> owner.approval(pending.owner)).ifPresent(result -> observed(pending, result));
        } catch (RuntimeException | LinkageError unavailable) { /* Preserve the original id; no retry. */ }
    }

    /** Includes approvals whose physical or paid-information result is still being reconciled. */
    boolean awaiting(DialogueTarget target) {
        Pending pending = waiting.get(target.playerId());
        return pending != null && pending.target.equals(target) || checkingGift(target);
    }

    /** Only a current one-way item request to the same player and resident, excluding paid information. */
    boolean awaitingGift(DialogueTarget target) {
        return currentGift(target).isPresent() || checkingGift(target);
    }

    /** The original displayed free gift for which this player still has an active choice. */
    Optional<AgreementButtons.Offer> actionableGift(DialogueTarget target) {
        Pending pending = waiting.get(target.playerId());
        if (pending == null || !pending.target.equals(target) || pending.shown == null || pending.clicked
                || !pending.freeGift() || !live(pending)) { return Optional.empty(); }
        try {
            return provider.get().flatMap(owner -> owner.approval(pending.owner))
                    .filter(result -> result.offerId().equals(pending.owner.id())
                            && result.state() == ResidentActionPort.ApprovalState.OFFERED
                            && result.requestId().isEmpty() && result.progress().isEmpty())
                    .map(result -> pending.shown);
        } catch (RuntimeException | LinkageError unavailable) { return Optional.empty(); }
    }

    private boolean checkingGift(DialogueTarget target) {
        var check = checking.get(target.playerId());
        return check != null && check.target().equals(target);
    }

    /** Original Villagers offer by which a submitted gift can be read through physical completion. */
    Optional<ResidentActionPort.ApprovalOffer> currentGift(DialogueTarget target) {
        Pending pending = waiting.get(target.playerId());
        return pending != null && pending.target.equals(target) && pending.information.isEmpty()
                && pending.owner.ask().kind() == ResidentActionPort.Kind.TAKE && live(pending)
                ? Optional.of(pending.owner) : Optional.empty();
    }

    public void end(DialogueTarget target) {
        if (checkingGift(target)) { checking.remove(target.playerId()); }
        Pending pending = waiting.get(target.playerId());
        if (pending != null && pending.target.equals(target)) {
            waiting.remove(target.playerId(), pending);
            display.revoke(target.playerId());
            withdraw(pending);
        }
    }

    private boolean live(Pending pending) {
        Instant now = clock.instant();
        return !closed && waiting.get(pending.target.playerId()) == pending && inScope(pending)
                && !now.isBefore(pending.issuedAt) && now.isBefore(pending.owner.expiresAt());
    }
    private boolean current(DialogueTarget target) {
        try { return scope.apply(target).getAsBoolean(); } catch (RuntimeException | LinkageError unavailable) { return false; }
    }
    private boolean inScope(Pending pending) { try { return !closed && pending.scope.getAsBoolean(); } catch (RuntimeException | LinkageError unavailable) { return false; } }
    private void refuse(Pending pending, String text) {
        if (waiting.remove(pending.target.playerId(), pending)) {
            display.revoke(pending.target.playerId());
            withdraw(pending);
            tell(pending.target, text);
        }
    }
    private void tell(DialogueTarget target, String text) { if (!closed && current(target)) { notice.accept(target.playerId(), text); } }
    private void onMain(Runnable action) { try { dispatch.accept(() -> { if (!closed) { action.run(); } }); } catch (RuntimeException refused) { } }
    private void withdraw(Pending pending) {
        if (pending == null || !pending.groundOffer) { return; }
        try { provider.get().ifPresent(owner -> owner.withdrawGiftApproval(pending.owner)); }
        catch (RuntimeException | LinkageError unavailable) { /* Owner expiry still bounds the original. */ }
    }

    @Override public void close() {
        closed = true;
        checking.clear();
        waiting.values().forEach(pending -> { display.revoke(pending.target.playerId()); withdraw(pending); });
        waiting.clear();
    }

    /** Session token for the private preflight before a physical-drop-capable offer is prepared. */
    private record GiftCheck(DialogueTarget target, BooleanSupplier current, Instant started) {
        boolean live(Instant now) {
            try {
                return !now.isBefore(started) && now.isBefore(started.plus(AgreementButtons.MAX_LIFETIME))
                        && current.getAsBoolean();
            } catch (RuntimeException | LinkageError unavailable) { return false; }
        }
    }

    private static final class Pending {
        final DialogueTarget target;
        final ResidentActionPort.ApprovalOffer owner;
        final Optional<PaidTalk.Offer> information;
        final BooleanSupplier scope;
        final Instant issuedAt;
        final boolean groundOffer;
        AgreementButtons.Offer shown;
        PaidTalkOfferStore.Offer correlation;
        boolean clicked;
        boolean freeGift() {
            return information.isEmpty() && owner.ask().kind() == ResidentActionPort.Kind.TAKE
                    && owner.ask().residentGives().isEmpty() && !owner.ask().playerGives().isEmpty();
        }
        Pending(DialogueTarget target, ResidentActionPort.ApprovalOffer owner, Optional<PaidTalk.Offer> information, BooleanSupplier scope, Instant issuedAt, boolean groundOffer) {
            this.target = target; this.owner = owner; this.information = information; this.scope = scope; this.issuedAt = issuedAt; this.groundOffer = groundOffer;
        }
    }
}
