package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * One player's part in an open conversation with a resident: who the player is, the
 * {@link Gathering} around that resident which the player has joined, the player's own line
 * waiting for or being given its answer, and what will be remembered of the player.
 *
 * <p>{@link PlayerDialogueService} creates one when a player's conversation opens. It,
 * {@link DialogueTurns} and {@link TurnKnowledge}, which run under its monitor, are the only
 * readers and writers; every field is guarded by that monitor, and nothing here is thread-safe on
 * its own. The target never changes during a session. What the gathering shares is reached
 * through it: the character binding, the hold and the turns already spoken by anyone in the
 * conversation. The session itself holds the player's turns that no memory request has read yet,
 * which the service hands to {@link ConversationMemoryWriter} when the talk has run long and when
 * it ends, and the hints that request is given. The counters are in server ticks and are
 * advanced by the service's sweep.
 *
 * <p>A session opened by the resident's first word ({@link #firstWordUnanswered}) is not yet the
 * player's conversation. Only a right-click or an in-range named reply opens that player's chat. An invitation left
 * unanswered for {@link PlayerDialogueService#FIRST_WORD_TICKS} after publication is forgotten.
 */
final class DialogueSession {
    final DialogueTarget target;
    /** One unpriced food discussion waiting for this player to clarify quantity on their next turn. */
    FreeFoodShare.Offer foodQuestion;
    /** The exact food this resident last declined from this player in the open conversation. */
    Optional<ResidentActionPort.Stack> declinedGift = Optional.empty();
    /** The conversation around the resident, which this player shares with any others talking to it. */
    final Gathering gathering;
    /** The gathering's binding: the resident's character for as long as the conversation lasts. */
    final Binding binding;
    private final List<PublishedDialogue> unremembered = new ArrayList<>();
    private int unrememberedCharacters;
    /** The gathering's hold. */
    final ConversationHolds.Hold hold;
    /** This player's line, waiting its turn or being answered; null when they have none. */
    Turn pending;
    /** Ticks without a line from this player or a reply to them; a pending turn is never idle. */
    java.util.Optional<ai.epic.core.api.WorldPosition> lastPresentPlayer = java.util.Optional.empty();
    int idleTicks;
    /** Tick of the latest intentional click, when the installed adapter supplies a server clock. */
    OptionalInt clickedAtTick = OptionalInt.empty();
    /** Ticks the player still has to walk over to a resident that answered from afar. */
    int approachTicks;
    /** What the newest turn's prompt held of this player's earlier talks: a memory request's hint. */
    List<String> knownOfPlayer = List.of();
    /** What the character thought of this player at the newest turn, which the memory request may revise. */
    Optional<String> opinionOfPlayer = Optional.empty();
    /** The name this player had given the character at the newest turn, if any. */
    Optional<String> knownAs = Optional.empty();
    /** What the character had heard others say of this player at the newest turn, while that still counted. */
    Optional<String> heardOfPlayer = Optional.empty();
    /** What the character thought, at the newest turn, of the people it can name, by the id of the name. */
    Map<UUID, String> thoughtOfNamed = Map.of();
    /** The promises between the character and this player still open at the newest turn, newest first. */
    List<ActorMemoryEntry> openPromises = List.of();
    /** What the newest turn's context said the character could part with, by the words it names each thing by. */
    Map<String, Integer> counts = Map.of();
    /** The places the conversation's memory request may set a meeting at ({@link Appointments}); none while off. */
    List<String> meetingPlaces = List.of();
    /** Where this player stood with the character at the newest turn, if anywhere. */
    Optional<ai.epic.minds.memory.ConversationRecollection.Regard> regard = Optional.empty();
    /** The older memories of this player due to fold at the newest turn, if any. */
    Optional<MemoryFold> fold = Optional.empty();
    /** Whom the character offered to tell of for pay at the newest turn, and its price for each. */
    List<PaidTalk.Offer> forPay = List.of();
    /** Most things kept of what a conversation's prompts held of other people. */
    static final int MAX_PASSED_ON = 32;
    /**
     * What this conversation's prompts held of other people, hearsay and what was bought, as worded
     * for this player: the memory request is told it and may keep none of it as a memory of the
     * player. Kept for the whole conversation, since a later stretch can go back over it.
     */
    private final Set<String> passedOn = new LinkedHashSet<>();
    /** What the resident could do as last reported for this conversation, so a change is logged once. */
    String menuReported = "";
    /** The hearsay counts last reported for this conversation, so a change is logged once. */
    String gossipReported = "";
    /** Whether the player has said anything yet; a conversation opened by a click and left silent ends sooner. */
    boolean playerSpoke;
    /** True for a resident-initiated session, including after the player clicks but stays silent. */
    boolean beganWithInvitation;
    /** Whether the resident spoke first and the player has not yet answered by a gesture. */
    boolean firstWordUnanswered;
    /** This player's remembered gifts to the resident, as memory lines ({@code Dealings.receivedFrom}); read by {@link ThanksForGoods}. */
    java.util.List<String> receivedFromPlayer = java.util.List.of();
    /** Only a successful explicit opening gives this session the player’s chat. */
    boolean explicitlyOpened;
    /** Present only after Villagers issued this player a lease to join the exact two original residents. */
    EncounterConversations.Membership encounter;
    /**
     * The turn to another resident the player asked for while this conversation's reply to them
     * was still being written, by a right-click or a line aimed at it; {@link ResidentSwitch} makes
     * it once that reply is done. A later one replaces it.
     */
    AfterReply afterReply;

    /** A switch to another resident waiting for a reply: what makes it, and what drops it when replaced. */
    record AfterReply(Runnable make, Runnable drop) {
    }
    /** Ticks a first word has waited for its answer since it was spoken. */
    int firstWordTicks;

    DialogueSession(DialogueTarget target, Gathering gathering) {
        this.target = target;
        this.gathering = gathering;
        this.binding = gathering.binding;
        this.hold = gathering.hold;
    }

    /** The last published inquiry of this speaker, usable only while its original listeners still cover the reply. */
    Optional<BarterDirection.Discussion> lastBarter = Optional.empty();

    /** The turns of the conversation that this player spoke or heard, oldest first. */
    List<PublishedDialogue> history() {
        return gathering.historyFor(target.playerId());
    }

    /** Notes what a prompt of this conversation held of other people. */
    void notePassedOn(List<ActorMemoryEntry> ofOthers) {
        for (ActorMemoryEntry heard : ofOthers) {
            if (passedOn.size() < MAX_PASSED_ON) {
                passedOn.add(heard.summary());
            }
        }
    }

    /** What the prompts of this conversation held of other people so far, in the order first shown. */
    List<String> passedOn() {
        return List.copyOf(passedOn);
    }

    /** Keeps a published turn for the next memory request; a canned line is never passed here. */
    void keepForMemory(PublishedDialogue turn) {
        unremembered.add(turn);
        unrememberedCharacters += turn.playerText().length() + turn.residentText().length();
    }

    /** How many published turns no memory request has read yet. */
    int unrememberedTurns() {
        return unremembered.size();
    }

    /** The characters of speech in those turns. */
    int unrememberedCharacters() {
        return unrememberedCharacters;
    }

    /** Hands over the turns no memory request has read yet, oldest first, and holds none after. */
    List<PublishedDialogue> takeUnremembered() {
        List<PublishedDialogue> taken = List.copyOf(unremembered);
        unremembered.clear();
        unrememberedCharacters = 0;
        return taken;
    }

    /**
     * One player line on its way to a reply: the stage it owns (recall, then generation) once it
     * is the one its gathering is answering, the correlation id its results must carry, and the
     * outcome its caller waits on. A turn is invalidated before its caller is completed, so late
     * work finds it finished.
     */
    static final class Turn {
        final UUID id = UUID.randomUUID();
        /** Unknown private receipt state suppresses new paid offers, never unrelated speech. */
        boolean paidTalkReady;
        final DialogueSession session;
        final String input;
        final boolean farewell;
        /** Whether this is the resident's own first word: {@link #input} is what the player did, said by nobody. */
        final boolean firstWord;
        final CompletableFuture<DialogueTurnResult> result = new CompletableFuture<>();
        /** The asynchronous stage this turn is waiting on, cancelled if the turn ends first. */
        CompletableFuture<?> owned;
        /** Present while an opening turn waits for its resident to stop; null once it may start. */
        HoldWait wait;
        /** The turn waited for its resident, which may have been carried out of talking distance. */
        boolean heardFromAfar;
        /** The other players in hearing when the prompt was made: the only ones the reply is shown to. */
        List<UUID> listeners = List.of();
        /** Peers to whom Paper actually sent this player's words before generation or queueing. */
        final Set<UUID> inputRecipients = new LinkedHashSet<>();
        java.util.Set<UUID> participants = java.util.Set.of();
        boolean finished;
        /** Whether nobody's line asked for this turn: {@link #input} is a stage direction, not the player's words. */
        boolean unasked;
        /** Prompt-time menu; its price authority must still match the owner's before publication. */
        Optional<ActionMenu> menu = Optional.empty();
        /** Villagers explicitly offered the native gift window for this same speaker during this turn. */
        boolean giftWindow;
        /** Bounded food terms grounded before inference in this player's own statement and active session. */
        Optional<FreeFoodShare.Offer> offeredFood = Optional.empty();
        /** Item direction from this player’s own barter wording, without either party’s agreement. */
        Optional<BarterDirection> barter = Optional.empty();
        Optional<FoodGiftInvitation> foodInvitation = Optional.empty();
        boolean visitorCrouching;

        Turn(DialogueSession session, String input, boolean farewell) {
            this(session, input, farewell, false);
        }

        Turn(DialogueSession session, String input, boolean farewell, boolean firstWord) {
            this.session = session;
            this.input = input;
            this.farewell = farewell;
            this.firstWord = firstWord;
        }
    }
}
