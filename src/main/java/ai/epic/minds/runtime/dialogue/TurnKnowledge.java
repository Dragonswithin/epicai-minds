package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Makes one turn's prompt out of what a resident brings to it besides the conversation itself:
 * its character sheet, what it knows of its village's places, the music it can hear
 * ({@link MusicKnowledge}), and what it remembers and may pass on.
 *
 * <p>{@link PlayerDialogueService} calls {@link #prompt} under its monitor, on the server thread,
 * once a turn's memories have been recalled and its participants recaptured. No source can fail
 * the turn on its own account: a sheet not yet on hand is asked for and the turn goes ahead on the
 * character's traits, and a village with no name yet is asked to be named ({@link VillageNames})
 * and spoken of without one meanwhile. The resident is also handed to the supplied village-news
 * owner ({@code VillageBuildingTalk} in the plugin), which may have it learn of building in its
 * village that it did not witness, for a later turn; nothing it does can fail this one.
 * {@link TurnMemories#select} then chooses, by the character's nature, the
 * operator's {@code dialogue.gossip-enabled}, the line being answered and whether anybody else is
 * in hearing ({@code turn.listeners}), which of the recalled memories the prompt may hold.
 * This is the one place a character's memories pass on their way to a model, so what one player
 * said can reach another's conversation only through that rule. What a character tells only for
 * pay ({@link PaidTalk}) is chosen there too: it can be paid in a turn whose menu lets it accept
 * things and for which EpicAI-Core's economy gives prices (one read of the supplied tariff source,
 * {@link TalkEconomy#tariff} in the plugin, for the whole turn), its price moves with the emeralds
 * that menu says it carries and with Core's factors and values, and what this player has already
 * paid to hear of is told to it by the caller. The recalled memories also give the turn the mood recent events left the
 * character in ({@link LingeringMood}): a word for what befell it, never a memory or who did it.
 * And they give what passes between the resident and this player beyond talk ({@link Dealings}):
 * the promises still open, a favour owed, and on the first turn of a talk a need it may ask them
 * to meet, from Villagers' wishlist; and, with {@code dialogue.appointments} on, a meeting agreed
 * with this player that is still open ({@link Appointments}), under {@code you_agreed_to_meet_them},
 * or, while none is and the resident may agree one, {@code you_may_arrange_to_meet}.
 *
 * <p>The choice is noted on the session: what was remembered and thought of this player, the
 * name this player had given, what the character had heard said of them and what it thinks of
 * the people it can name become the hint for the conversation's own memory request, as do the
 * promises open between them, what the turn's menu said the resident could part with, the places
 * a meeting may be set at ({@link Appointments#placesFor}) and the older
 * memories of the player due to fold ({@link MemoryFold}), and what the
 * prompt held of other people, which that request may not keep as a memory of the player; whom it offered to
 * tell of for pay is kept for judging what its reply proposes, and what was passed on of others is reported to
 * operators, once for a conversation and again only if it changes: {@code Resident gossip:
 * passed=<n> in_confidence=<n> withheld=<n> for_pay=<n> bought=<n> silent=<n> character=<uuid>
 * actor=<uuid> player=<uuid>}, the last count being the people it knows and says nothing of
 * ({@link TurnMemories#silentOf}). The line
 * carries no word of any memory, and none is written for a conversation in which the character
 * knows nothing of anyone else. What the resident could do that turn is reported likewise, once for
 * a conversation and again when it changes: {@code Resident menu: offered=<kinds|none>
 * withheld=<kind:code,...|none|all:no_menu> places=<label|...|none> character=<uuid> actor=<uuid>
 * player=<uuid>}, so that a
 * reply that agrees to something no action followed can be read against what was on offer. This
 * owner keeps no state of its own and performs no generation,
 * publication or storage.
 *
 * <p>{@link #prewarm} makes the prompt for a cache pre-warm ({@link CachePrewarm}): the resident's
 * sheet as it stands and its village, the parts of the turn's cached prefix, and nothing of memory,
 * of this player or of the talk. It asks for no sheet or name, hears no village news, notes nothing on
 * the session and reports nothing.
 */
public final class TurnKnowledge {
    private final VillageKnowledge village;
    private final CharacterSheets sheets;
    private final VillageNames names;
    private final MusicKnowledge music;
    private final boolean gossip;
    private final Supplier<Optional<PaidTalk.Tariff>> tariffs;
    private final Consumer<VillagerMindContext> villageNews;
    private final boolean appointments;
    private final Consumer<String> log;

    /** As the five-argument form, for villages that are never named from here. */
    public TurnKnowledge(VillageKnowledge village, CharacterSheets sheets, boolean gossip, Consumer<String> log) {
        this(village, sheets, VillageNames.none(), gossip, log);
    }

    /** Knowledge whose residents hear no music, tell nothing for pay and hear no village news. */
    public TurnKnowledge(VillageKnowledge village, CharacterSheets sheets, VillageNames names, boolean gossip,
                         Consumer<String> log) {
        this(village, sheets, names, MusicKnowledge.none(), gossip, Optional::empty, resident -> { }, false, log);
    }

    /**
     * @param village what a resident knows of its own village's places
     * @param sheets the owner of written character sheets
     * @param names the owner that has a village named when a player talks in one that has no name
     * @param music what a resident hears of the music played near it
     * @param gossip false when the operator has switched sharing between players off
     * @param tariffs what a turn's prices for talk are worked out from, read once for a turn in
     *     which the resident may accept things; empty when there are none, and nothing is for pay
     * @param villageNews told of the resident at each turn, on the server thread, so that it may
     *     learn what its village has been saying; it must not block
     * @param appointments whether a resident and a player may agree a meeting ({@link Appointments},
     *     {@code dialogue.appointments})
     * @param log receives the operator line for what a resident passes on
     */
    public TurnKnowledge(VillageKnowledge village, CharacterSheets sheets, VillageNames names, MusicKnowledge music,
                         boolean gossip, Supplier<Optional<PaidTalk.Tariff>> tariffs,
                         Consumer<VillagerMindContext> villageNews, boolean appointments, Consumer<String> log) {
        this.appointments = appointments;
        this.village = Objects.requireNonNull(village, "village");
        this.sheets = Objects.requireNonNull(sheets, "sheets");
        this.names = Objects.requireNonNull(names, "names");
        this.music = Objects.requireNonNull(music, "music");
        this.gossip = gossip;
        this.tariffs = Objects.requireNonNull(tariffs, "tariffs");
        this.villageNews = Objects.requireNonNull(villageNews, "villageNews");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** A resident with no written sheet and no knowledge of places, which gossips as its nature has it. */
    public static TurnKnowledge plain() {
        return new TurnKnowledge(VillageKnowledge.none(), CharacterSheets.none(), true, line -> { });
    }

    /**
     * The prompt for a cache pre-warm of this session's first turn: the same sheet, village and menu
     * presence that make the turn's system text, reply format and setting, with no memory recalled,
     * no history and a stage direction for input. Pure apart from its reads of the sheet and village
     * owners; server thread.
     *
     * @param menu what the resident may do for the player, read as the first turn would read it
     */
    PlayerDialoguePrompt prewarm(DialogueSession session, Optional<ActionMenu> menu) {
        DialogueTarget target = session.target;
        return new PlayerDialoguePrompt(session.binding, UUID.randomUUID(), target.playerId(), target.playerName(),
                CachePrewarm.STAGE_DIRECTION, TurnMemories.of(List.of()), List.of(), menu, village.forTurn(target),
                sheets.known(target.characterId()), false, Optional.empty(), Optional.empty(), Optional.empty(),
                false, false, false, Optional.empty());
    }

    /**
     * The prompt for one turn.
     *
     * @param resident the freshly captured resident the session is with
     * @param recalled the character's memories as storage returned them, newest first
     * @param menu what the resident may do for the player this turn, when it may act at all
     * @param now when the turn is made, against which recent events leave a mood ({@link LingeringMood})
     */
    PlayerDialoguePrompt prompt(DialogueSession session, DialogueSession.Turn turn, VillagerMindContext resident,
                                List<ActorMemoryEntry> recalled, Optional<ActionMenu> menu,
                                Instant now) {
        DialogueTarget target = session.target;
        try {
            sheets.want(resident);
        } catch (RuntimeException failure) {
            // The turn goes ahead on the character's traits; its sheet is asked for again next turn.
        }
        try {
            names.want(resident);
        } catch (RuntimeException failure) {
            // The village is spoken of without a name; it is asked for again next turn.
        }
        try {
            villageNews.accept(resident);
        } catch (RuntimeException failure) {
            // What the village says is heard another turn.
        }
        boolean overheard = !turn.listeners.isEmpty() || session.encounter != null;
        // It can be paid where it may accept things and Core prices talk; the emeralds it carries are
        // what one more is worth to it.
        PaidTalk.Market market = menu.filter(ignored -> turn.paidTalkReady).filter(ActionMenu::takes)
                .flatMap(offered -> tariffs.get()
                        .map(tariff -> new PaidTalk.Market(true, offered.carries(PaidTalk.COIN), tariff)))
                .orElse(PaidTalk.Market.CLOSED);
        TurnMemories memories = TurnMemories.select(recalled, target.playerId(), PersonaTraits.of(target.characterId()), gossip, turn.input, overheard, Optional.empty(), market);
        session.forPay = memories.forPay();
        // What it tells this player of others is no memory of this player: the memory request is told so.
        session.notePassedOn(memories.hearsay());
        session.notePassedOn(memories.bought());
        session.knownOfPlayer = MemoryRequestHints.knownOf(recalled, target.playerId(), memories.names().ofThisOne());
        session.opinionOfPlayer = memories.opinion();
        session.knownAs = memories.names().ofThisOne();
        session.heardOfPlayer = memories.heardOfThem();
        // With sharing switched off nothing said of one person shapes a view of them.
        session.thoughtOfNamed = gossip ? MemoryRequestHints.thoughtOfNamed(recalled, memories.names()) : Map.of();
        session.openPromises = Dealings.openPromises(recalled, target.playerId(), now);
        session.receivedFromPlayer = Dealings.receivedFrom(recalled, target.playerId());
        session.counts = menu.map(ActionMenu::counts).orElse(Map.of());
        session.fold = MemoryFold.due(recalled, target.playerId());
        session.regard = ResidentRelations.standing(recalled, target.playerId(), false);
        session.meetingPlaces = appointments ? Appointments.placesFor(recalled, target.playerId(),
                menu.map(ActionMenu::places).orElse(List.of()), now) : List.of();
        report(session, memories);
        reportMenu(session, menu);
        List<PublishedDialogue> history = session.gathering.historyFor(target.playerId(), turn.listeners);
        Optional<JsonObject> dealings = Dealings.block(recalled, target.playerId(), memories.opinion(),
                resident.wishlist(), history.isEmpty(), turn.input, now,
                overheard ? Optional.of(PersonaTraits.of(target.characterId())) : Optional.empty());
        Optional<ai.epic.minds.memory.ConversationRecollection.Meeting> meeting = appointments
                ? Appointments.open(recalled, target.playerId(), now) : Optional.empty();
        if (turn.barter.isPresent()) {
            var barter = turn.barter.orElseThrow();
            JsonObject block = dealings.orElseGet(JsonObject::new);
            JsonObject terms = new JsonObject();
            if (barter.question() != BarterDirection.Question.NONE) {
                terms.addProperty("clarify_before_offering", barter.clarifyingQuestion());
            } else {
                if (barter.residentCount() > 0) { terms.addProperty("resident_quantity_requested", barter.residentCount()); }
                if (barter.playerCount() > 0) { terms.addProperty("player_quantity_offered", barter.playerCount()); }
                terms.addProperty("resident_gives", barter.residentItem());
                terms.addProperty("player_offers", barter.playerItem());
                terms.addProperty("state", "The player is asking about swapping these goods. You may decline. If willing, propose a TRADE with exact quantities on these sides. Only taking the merchant result accepts it.");
            }
            block.add("this_players_barter_inquiry", terms);
            dealings = Optional.of(block);
        }
        if (turn.foodInvitation.filter(invitation -> invitation.available(menu)).isPresent()) {
            JsonObject block = dealings.orElseGet(JsonObject::new);
            var invitation = turn.foodInvitation.orElseThrow();
            JsonObject terms = new JsonObject();
            terms.addProperty("offered_item", invitation.itemKey());
            terms.addProperty("state", "The player offered some as a gift. If willing, name your exact share in TAKE in this reply. Nothing is owed in return. The player still has to choose.");
            block.add("this_players_food_offer", terms);
            dealings = Optional.of(block);
        }
        if (turn.offeredFood.isPresent()) {
            var food = turn.offeredFood.orElseThrow();
            JsonObject block = dealings.orElseGet(JsonObject::new);
            JsonObject terms = new JsonObject();
            terms.addProperty("offered_item", food.key());
            terms.addProperty("up_to", food.total());
            if (food.share() != null) { terms.addProperty("offered_share", food.share()); }
            terms.addProperty("state", "offered, not delivered; if you want a share, specify the exact TAKE in this reply");
            block.add("this_players_food_offer", terms);
            dealings = Optional.of(block);
        }
        if (meeting.isPresent() || !session.meetingPlaces.isEmpty()) {
            JsonObject block = dealings.orElseGet(JsonObject::new);
            meeting.ifPresentOrElse(agreed -> block.add("you_agreed_to_meet_them", Appointments.reminder(agreed)),
                    () -> block.addProperty("you_may_arrange_to_meet", true));
            dealings = Optional.of(block);
        }
        Optional<PlayerDialoguePrompt.JoinedResidents> joined = Optional.ofNullable(session.encounter).flatMap(member ->
                member.companion(target).map(name -> new PlayerDialoguePrompt.JoinedResidents(name,
                        Optional.ofNullable(member.voiced().heard().get(target.playerId())))));
        return new PlayerDialoguePrompt(session.binding, turn.id, target.playerId(), target.playerName(),
                turn.input, memories, history, menu, village.forTurn(target),
                sheets.known(target.characterId()), overheard, music.forTurn(target),
                LingeringMood.of(recalled, target.characterId(), now), dealings, !turn.unasked, turn.giftWindow, turn.visitorCrouching, joined);
    }

    /** What the resident could do this turn, logged when it changes within a conversation. */
    private void reportMenu(DialogueSession session, Optional<ActionMenu> menu) {
        String offered = menu.map(ActionMenu::summary).orElse("offered=none withheld=all:no_menu");
        if (offered.equals(session.menuReported)) {
            return;
        }
        session.menuReported = offered;
        try {
            log.accept("Resident menu: " + offered + " character=" + session.target.characterId() + " actor="
                    + session.target.actorId() + " player=" + session.target.playerId());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a resident says.
        }
    }

    private void report(DialogueSession session, TurnMemories memories) {
        String counts = "passed=" + memories.hearsay().size() + " in_confidence=" + memories.confidencesPassedOn()
                + " withheld=" + memories.withheld() + " for_pay=" + memories.forPay().size() + " bought="
                + memories.bought().size() + " silent=" + memories.silentOf().size();
        boolean nothingOfOthers = memories.hearsay().isEmpty() && memories.withheld() == 0
                && memories.forPay().isEmpty() && memories.bought().isEmpty() && memories.silentOf().isEmpty();
        if (counts.equals(session.gossipReported) || (session.gossipReported.isEmpty() && nothingOfOthers)) {
            return;
        }
        session.gossipReported = counts;
        try {
            log.accept("Resident gossip: " + counts + " character=" + session.target.characterId() + " actor="
                    + session.target.actorId() + " player=" + session.target.playerId());
        } catch (RuntimeException ignored) {
            // A logger that fails must not change what a resident says.
        }
    }
}
