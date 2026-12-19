package ai.epic.minds.runtime.dialogue;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.runtime.ActorMindService;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import ai.epic.minds.runtime.dialogue.PlayerDialoguePort.Presence;
import ai.epic.minds.runtime.dialogue.ResidentActionPort.Kind;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;

/** Builds the offline dialogue service and controllable Villagers offer/receipt port used by player-action tests. */
abstract class DialogueActionFixture {
    final ActorMindService minds = mock(ActorMindService.class);
    final ConversationMemoryWriter writer = mock(ConversationMemoryWriter.class);
    final ActorMemoryBindings bindings = new ActorMemoryBindings(16);
    final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    final List<LanguageModelRequest> requests = new ArrayList<>();
    final List<CompletableFuture<LanguageModelResult>> generations = new ArrayList<>();
    final List<String> proposalLog = new ArrayList<>();
    final List<String> notices = new ArrayList<>();
    final List<String> giftReplies = new ArrayList<>();
    final List<String> order = new ArrayList<>();
    final UUID player = UUID.randomUUID();
    final UUID actor = UUID.randomUUID();
    final UUID character = slowToTalkOfOthers();
    final UUID entity = UUID.randomUUID();
    final DialogueTarget target = new DialogueTarget(actor, character, entity, player, "Sam", "Bob");
    final FakeActions port = new FakeActions();
    final UUID world = UUID.randomUUID();
    Presence presence = Presence.PRESENT;
    boolean publishes = true;
    boolean servesFoodRegistry;
    PlayerDialogueService service;
    ConversationActions actions;
    ApprovalTestHarness approvals;

    @BeforeEach
    void openableConversationWithActions() {
        VillagerMindContext resident = new VillagerMindContext(actor, character, "Bob", "farmer", "male", "home",
                "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_observed");
        when(minds.bind(any())).thenAnswer(call -> ApiResult.success(bindings.bind(call.getArgument(0), character)));
        when(minds.captureResident(any())).thenReturn(ApiResult.success(resident));
        when(minds.isCurrent(any())).thenAnswer(call -> bindings.isCurrent(call.getArgument(0)));
        when(minds.unbind(any())).thenAnswer(call -> bindings.unbind(call.<Binding>getArgument(0)));
        when(minds.recall(any(), anyInt(), any())).thenReturn(CompletableFuture.completedFuture(List.of()));
        when(minds.spendRefusal(any(), any())).thenReturn(Optional.empty());
        when(minds.generateDialogue(any(), any())).thenAnswer(call -> {
            requests.add(PlayerDialogueGrounding.ground(call.getArgument(1), resident));
            CompletableFuture<LanguageModelResult> future = new CompletableFuture<>();
            generations.add(future);
            return future;
        });
        PlayerDialoguePort dialoguePort = new PlayerDialoguePort() {
            @Override
            public ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId) {
                return ApiResult.success(target);
            }

            @Override
            public boolean publish(DialogueTarget expected, String text) {
                order.add("published " + text);
                return publishes;
            }

            @Override
            public boolean isFoodItem(String item) {
                return servesFoodRegistry && item.equals("minecraft:bread");
            }

            @Override
            public boolean isItem(String item) {
                return item.equals("minecraft:bread") || item.equals("minecraft:stone_axe");
            }

            @Override
            public Presence presence(DialogueTarget open) {
                return presence;
            }

            @Override
            public void notice(UUID playerId, String text) {
                notices.add(text);
            }
        };
        ConversationHolds holds = new ConversationHolds(Optional::empty, () -> true, callbacks::add, line -> { });
        approvals = new ApprovalTestHarness(() -> Optional.of(port), talk -> service.approvalScope(talk), callbacks::add,
                (id, text) -> notices.add(text));
        actions = new ConversationActions(() -> Optional.of(port),
                id -> new ActionSenses(Map.of("minecraft:bread", 6), List.of()), (id, text) -> notices.add(text),
                proposalLog::add, approvals.approvals, (recipient, words) -> {
                    assertEquals(target, recipient);
                    giftReplies.add(words);
                });
        service = new PlayerDialogueService(minds, dialoguePort, callbacks::add, () -> true,
                Clock.fixed(Instant.parse("2026-11-09T12:00:00Z"), ZoneOffset.UTC),
                new PlayerDialogueSettings(true, 8, 4, 6, 24.0, 32, 300), writer, holds, actions,
                new TurnKnowledge(new VillageKnowledge(() -> Optional.of(id -> Optional.of(
                        new VillagePlacesPort.Village(world, 0, 64, 0, 48, 24, false,
                                List.of(new VillagePlacesPort.Place("the village bell", 0, 64, -20, Optional.empty()))))),
                        id -> Optional.of(new WorldPosition(world, "minecraft:overworld", 0, 64, 0, 0f, 0f))),
                        CharacterSheets.none(), VillageNames.none(), MusicKnowledge.none(), true,
                        () -> Optional.of(TalkTariffs.shipped()), heard -> { }, false, line -> { }), line -> { });
    }

    private static UUID slowToTalkOfOthers() {
        for (long index = 1; index < 100_000; index++) {
            UUID candidate = new UUID(91, index);
            PersonaTraits nature = PersonaTraits.of(candidate);
            if (nature.level(Trait.GOSSIP) == Level.LOW && nature.level(Trait.SHREWDNESS) == Level.MIDDLE
                    && nature.level(Trait.GENEROSITY) == Level.MIDDLE) {
                return candidate;
            }
        }
        throw new IllegalStateException("No character of that nature among the first hundred thousand.");
    }

    /** Reports the original offer, request and settlement separately to the actual dialogue service. */
    final class FakeActions implements ResidentActionPort {
        final Map<UUID, ApprovalOffer> offered = new java.util.HashMap<>();
        final Map<UUID, Approval> decisions = new java.util.HashMap<>();
        Optional<Prices> carriedPrices = Optional.empty();
        @Override
        public Optional<Prices> prices(UUID actorId, UUID playerId) { return carriedPrices; }

        final List<UUID> groundEligible = new ArrayList<>();
        final List<UUID> withdrawn = new ArrayList<>();

        public void withdrawGiftApproval(ApprovalOffer offer) {
            withdrawn.add(offer.id());
        }

        public PreparedApproval prepareGiftApproval(Ask ask) {
            var result = prepareApproval(ask);
            groundEligible.add(result.offer().orElseThrow().id());
            return new PreparedApproval(result.offer(), result.code(), true);
        }

        public PreparedApproval prepareApproval(Ask ask) {
            var offer = new ApprovalOffer(UUID.randomUUID(), ask, approvals.clock.instant().plusSeconds(60));
            offered.put(offer.id(), offer); return new PreparedApproval(Optional.of(offer), "offered");
        }
        public Optional<Approval> decideApproval(ApprovalOffer offer, UUID player, boolean agree) {
            if (!offer.equals(offered.get(offer.id())) || !player.equals(offer.ask().playerId())) { return Optional.empty(); }
            if (!decisions.containsKey(offer.id())) {
                var reply = agree ? submit(offer.ask()) : Answer.refused("declined");
                decisions.put(offer.id(), new Approval(offer.id(), agree ? ApprovalState.SUBMITTED : ApprovalState.DECLINED,
                        reply.requestId(), Optional.empty(), false, reply.code()));
            }
            return approval(offer);
        }
        public Optional<Approval> approval(ApprovalOffer offer) {
            if (hideApproval || !offer.equals(offered.get(offer.id()))) { return Optional.empty(); }
            var result = decisions.get(offer.id());
            if (result == null) {
                return Optional.of(new Approval(offer.id(), ApprovalState.OFFERED, Optional.empty(), Optional.empty(), false, "offered"));
            }
            if (result.groundGiftCompleted()) { return Optional.of(result); }
            var state = result.requestId().flatMap(this::progress);
            boolean paid = offer.ask().kind() == Kind.TAKE && state.filter(p -> p.ended() && p.succeeded()).isPresent();
            return Optional.of(new Approval(offer.id(), result.state(), result.requestId(), state, paid, result.code()));
        }

        final List<Ask> submitted = new ArrayList<>();
        final EnumSet<Kind> available = EnumSet.allOf(Kind.class);

        /** Villagers judges every trade fair here: a trade is put to the player only once judged. */
        @Override
        public Optional<Quote> quote(UUID actorId, UUID playerId, List<Stack> residentGives, List<Stack> playerGives) {
            return Optional.of(new Quote(true, "", List.of(), List.of()));
        }

        final List<UUID> cancelled = new ArrayList<>();
        UUID running;
        Progress progress;
        boolean hideApproval;

        @Override
        public Optional<Offer> offer(UUID actorId, UUID playerId) {
            return Optional.of(new Offer(available, Map.of(), List.of("home"), Optional.empty()));
        }

        @Override
        public Answer submit(Ask ask) {
            submitted.add(ask);
            order.add("submitted " + ask.kind());
            running = UUID.randomUUID();
            progress = new Progress(false, true, "accepted");
            return Answer.accepted(running, "accepted");
        }

        @Override
        public Optional<Progress> progress(UUID requestId) {
            return requestId.equals(running) ? Optional.of(progress) : Optional.empty();
        }

        @Override
        public void cancel(UUID requestId) {
            cancelled.add(requestId);
        }

        void end(boolean succeeded, String code) {
            progress = new Progress(true, succeeded, code);
        }
    }
    final void drainActionCallbacks() {
        while (!callbacks.isEmpty()) {
            callbacks.removeFirst().run();
        }
    }

}
