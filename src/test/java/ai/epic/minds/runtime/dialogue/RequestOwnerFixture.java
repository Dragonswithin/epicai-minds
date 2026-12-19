package ai.epic.minds.runtime.dialogue;
import java.util.*;
import java.time.*;
/** Accepts every request unless told to refuse, and reports the end the test sets. */
class RequestOwnerFixture implements ResidentActionPort {
    Clock clock = Clock.fixed(Instant.parse("2026-11-09T12:00:00Z"), ZoneOffset.UTC);
    final Map<UUID, ApprovalOffer> approvals = new HashMap<>();
    final Map<UUID, Approval> decisions = new HashMap<>();
    int decisionCalls;
    boolean loseDecisionReply;
    ApprovalState forcedState;
    final List<UUID> approvalReads = new ArrayList<>();
    @Override public PreparedApproval prepareApproval(Ask ask) {
        var offer = new ApprovalOffer(UUID.randomUUID(), ask, clock.instant().plusSeconds(60));
        approvals.put(offer.id(), offer); return new PreparedApproval(Optional.of(offer), "offered");
    }
    @Override public Optional<Approval> decideApproval(ApprovalOffer offer, UUID player, boolean agree) {
        if (!offer.equals(approvals.get(offer.id())) || !player.equals(offer.ask().playerId())) { return Optional.empty(); }
        if (decisions.containsKey(offer.id())) { return approval(offer); }
        decisionCalls++;
        var answer = agree ? submit(offer.ask()) : Answer.refused("declined");
        var state = !agree ? ApprovalState.DECLINED : answer.accepted() ? ApprovalState.SUBMITTED : ApprovalState.REFUSED;
        var result = new Approval(offer.id(), state, answer.requestId(), Optional.empty(), false, answer.code());
        decisions.put(offer.id(), result); return loseDecisionReply ? Optional.empty() : approval(offer);
    }
    @Override public Optional<Approval> approval(ApprovalOffer offer) {
        approvalReads.add(offer.id());
        var result = decisions.get(offer.id());
        if (result == null) { return Optional.of(new Approval(offer.id(), ApprovalState.OFFERED, Optional.empty(), Optional.empty(), false, "offered")); }
        var now = result.requestId().flatMap(this::progress);
        boolean paid = result.state() == ApprovalState.SUBMITTED && offer.ask().kind() == Kind.TAKE
                && now.filter(p -> p.ended() && p.succeeded() && p.code().equals("exchange_completed")).isPresent();
        return Optional.of(new Approval(result.offerId(), forcedState == null ? result.state() : forcedState, result.requestId(), now, forcedState == null && paid, result.code()));
    }
    boolean carriesMerchant;
    boolean storesMerchant;
    final List<Ask> merchantOpens = new ArrayList<>();
    final java.util.concurrent.CompletableFuture<Optional<UUID>> merchantWindow = new java.util.concurrent.CompletableFuture<>();
    @Override
    public java.util.concurrent.CompletionStage<Optional<UUID>> openMerchant(Ask ask) {
        merchantOpens.add(ask);
        return merchantWindow;
    }
    final List<Ask> submitted = new ArrayList<>();
    final List<UUID> cancelled = new ArrayList<>();
    final Map<UUID, Progress> progress = new HashMap<>();
    final Map<UUID, Integer> progressReads = new HashMap<>();
    Optional<Running> running = Optional.empty();
    Optional<Prices> prices = Optional.empty();
    /** Every trade is judged fair unless a test says otherwise; an empty judgement stops the offer. */
    Optional<Quote> quote = Optional.of(new Quote(true, "", List.of(), List.of()));
    Optional<Prices> store = Optional.empty();
    Optional<Quote> storeQuote = Optional.empty();
    Optional<CraftOffer> craft = Optional.empty();
    Optional<Quote> craftQuote = Optional.empty();
    Stack quotedMade;
    Optional<HireOffer> hire = Optional.empty();
    Optional<Quote> hireQuote = Optional.empty();
    String quotedWork;
    Optional<Quote> plantQuote = Optional.empty();
    String quotedPlant;
    Optional<Quote> placeQuote = Optional.empty();
    Stack quotedBlocks;
    int quotedMinutes;
    List<Stack> quotedResidentGives = List.of();
    List<Stack> quotedStoreGives = List.of();
    String refusal;
    UUID lastId;

    @Override
    public Optional<Prices> prices(UUID actorId, UUID playerId) {
        return prices;
    }

    @Override
    public Optional<Quote> quote(UUID actorId, UUID playerId, List<Stack> residentGives, List<Stack> playerGives) {
        quotedResidentGives = residentGives;
        return quote;
    }

    @Override
    public Optional<Quote> placeQuote(UUID actorId, UUID playerId, Stack blocks) {
        quotedBlocks = blocks;
        return placeQuote;
    }

    @Override
    public Optional<Quote> plantQuote(UUID actorId, UUID playerId, String itemKey, List<Stack> playerGives) {
        quotedPlant = itemKey;
        return plantQuote;
    }

    @Override
    public Optional<HireOffer> hireOffer(UUID actorId, UUID playerId) {
        return hire;
    }

    @Override
    public Optional<Quote> hireQuote(UUID actorId, UUID playerId, String work, int minutes, List<Stack> playerGives) {
        quotedWork = work;
        quotedMinutes = minutes;
        return hireQuote;
    }

    @Override
    public Optional<CraftOffer> craftOffer(UUID actorId, UUID playerId) {
        return craft;
    }

    @Override
    public Optional<Quote> craftQuote(UUID actorId, UUID playerId, Stack made, List<Stack> playerGives) {
        quotedMade = made;
        return craftQuote;
    }

    @Override
    public Optional<Prices> storePrices(UUID actorId, UUID playerId) {
        return store;
    }

    @Override
    public Optional<Quote> storeQuote(UUID actorId, UUID playerId, List<Stack> storeGives, List<Stack> playerGives) {
        quotedStoreGives = storeGives;
        return storeQuote;
    }

    @Override
    public Optional<Offer> offer(UUID actorId, UUID playerId) {
        return Optional.of(new Offer(EnumSet.allOf(Kind.class), Map.of(), List.of("home"), running, carriesMerchant, storesMerchant));
    }

    @Override
    public Answer submit(Ask ask) {
        if (refusal != null) {
            return Answer.refused(refusal);
        }
        submitted.add(ask);
        lastId = UUID.randomUUID();
        progress.put(lastId, new Progress(false, false, "accepted"));
        return Answer.accepted(lastId, "accepted");
    }

    @Override
    public Optional<Progress> progress(UUID requestId) {
        progressReads.merge(requestId, 1, Integer::sum);
        return Optional.ofNullable(progress.get(requestId));
    }

    @Override
    public void cancel(UUID requestId) {
        cancelled.add(requestId);
    }

    void end(boolean succeeded, String code) {
        progress.put(lastId, new Progress(true, succeeded, code));
    }
}
