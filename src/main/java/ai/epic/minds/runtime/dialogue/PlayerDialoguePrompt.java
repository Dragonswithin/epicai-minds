package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PersonaSheet;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable player-dialogue sources awaiting a fresh Villagers profile and exact prompt fitting.
 *
 * <p>The opaque binding identifies the actor and character for this request. Every supplied
 * memory and delivered turn is checked before any window or budget selection, so an omitted
 * foreign source cannot conceal an identity mismatch. Durable memories retain repository order
 * (newest first); recent turns retain chronological order and belong to this character. They are
 * the turns of the conversation that this player spoke or heard, as {@link Gathering#historyFor}
 * gives them: a turn another player spoke in this player's hearing was said aloud to both, and
 * {@link PlayerDialogueGrounding} marks whose it was.
 * Historical actor provenance may differ after character rebinding. Player input uses the
 * shared printable-ASCII ingress policy; other strings retain their exact content, and copied
 * source lists cannot be changed by the caller after admission.
 *
 * <p>{@code memories} is the turn's {@link TurnMemories}: what the character remembers, and
 * apart from that the hearsay its nature lets it pass on and what this player has paid it to tell.
 * This value refuses to be built with another player's memory among the remembered ones, or with
 * the player's own among the hearsay or among what was bought, so what one player said can reach
 * another's prompt only as hearsay that the gossip rule chose or that {@link PaidTalk} sold.
 *
 * <p>{@code actions} is the turn's {@link ActionMenu}, present when the resident can be asked to
 * act; its context block is added to the request and the reply may then propose an action.
 * {@code village} is {@link VillageKnowledge}'s entry for the turn, what the resident knows of its
 * own village's places from where it stands; it is copied on admission. {@code sheet} is the
 * character's written {@link PersonaSheet} when {@link CharacterSheets} has it on hand; it goes
 * into the role text, not the turn's context. {@code overheard} says that somebody besides this
 * player can hear the reply, which the context tells the character. {@code music} is
 * {@link MusicKnowledge}'s entry for the turn, the music the resident can hear where it stands and
 * what it makes of it; it is copied on admission. {@code lingeringMood} is {@link LingeringMood}'s
 * word for what recent events have left the character feeling, which the turn's context carries
 * when the body's present state gives no mood. {@code dealings} is {@link Dealings}'s entry for
 * the turn, the promises open between the two, a favour owed and a need the resident may ask this
 * player to meet; it is copied on admission. {@code playerName} is the
 * player's account name, kept for the caller's records and never put in a request: the character
 * knows the player by {@link TurnMemories#names} alone. {@code playerInput} distinguishes a
 * player's line from a code-owned stage direction. {@code visitorCrouching} records a visible current pose.
 *
 * <p>This value performs no live reads, generation, or persistence. {@link PlayerDialogueGrounding}
 * selects whole sources after the runtime captures the current profile; neither selection nor
 * this value changes the session's history or treats recorded speech as current world facts.
 */
public record PlayerDialoguePrompt(
        Binding binding,
        UUID turnId,
        UUID playerId,
        String playerName,
        String input,
        TurnMemories memories,
        List<PublishedDialogue> recentTurns,
        Optional<ActionMenu> actions,
        Optional<JsonObject> village,
        Optional<PersonaSheet> sheet,
        boolean overheard,
        Optional<JsonObject> music,
        Optional<String> lingeringMood,
        Optional<JsonObject> dealings,
        boolean playerInput,
        boolean giftWindow,
        boolean visitorCrouching,
        Optional<JoinedResidents> joinedResidents
) {
    /** The other resident present and, when available, the last public line this player actually received overhead. */
    public record JoinedResidents(String companion, Optional<String> lastHeard) {
        public JoinedResidents {
            Objects.requireNonNull(companion);
            Objects.requireNonNull(lastHeard);
        }
    }

    /** A conversation with a single resident. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
                                Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard,
                                Optional<JsonObject> music, Optional<String> lingeringMood, Optional<JsonObject> dealings,
                                boolean playerInput, boolean giftWindow, boolean visitorCrouching) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, overheard,
                music, lingeringMood, dealings, playerInput, giftWindow, visitorCrouching, Optional.empty());
    }

    /** A prompt without a separate owner-confirmed gift-window opening for this direct turn. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
                                Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard,
                                Optional<JsonObject> music, Optional<String> lingeringMood, Optional<JsonObject> dealings,
                                boolean playerInput) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, overheard,
                music, lingeringMood, dealings, playerInput, false, false);
    }

    /** A prompt with nothing passing between the resident and this player beyond talk. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village,
                                Optional<PersonaSheet> sheet, boolean overheard, Optional<JsonObject> music,
                                Optional<String> lingeringMood) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, overheard,
                music, lingeringMood, Optional.empty(), true);
    }

    /** A prompt for a resident whose recent events leave it in no particular mood. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village,
                                Optional<PersonaSheet> sheet, boolean overheard, Optional<JsonObject> music) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, overheard,
                music, Optional.empty());
    }

    /** A prompt for a resident that hears no music this turn. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village,
                                Optional<PersonaSheet> sheet, boolean overheard) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, overheard,
                Optional.empty());
    }

    /** A prompt for a resident that can only talk this turn and is told nothing of its village's places. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, Optional.empty(), Optional.empty());
    }

    /** A prompt for a resident whose character sheet is not on hand. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, Optional.empty());
    }

    /** A prompt whose memories are all the character's own, with nothing known of anyone else. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village,
                                Optional<PersonaSheet> sheet) {
        this(binding, turnId, playerId, playerName, input, TurnMemories.of(memories), recentTurns, actions, village,
                sheet);
    }

    /** A prompt for a reply nobody else is near enough to hear. */
    public PlayerDialoguePrompt(Binding binding, UUID turnId, UUID playerId, String playerName, String input,
                                TurnMemories memories, List<PublishedDialogue> recentTurns,
                                Optional<ActionMenu> actions, Optional<JsonObject> village,
                                Optional<PersonaSheet> sheet) {
        this(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, village, sheet, false);
    }

    /**
     * What the character calls the players it can see this turn: this player as the one it is
     * speaking with, and each by the name they gave it, for {@link ObservedBodyContext}.
     */
    public ObservedBodyContext.PlayerNames playerNames() {
        Map<UUID, String> given = new HashMap<>(memories.names().ofOthers());
        memories.names().ofThisOne().ifPresent(name -> given.put(playerId, name));
        return new ObservedBodyContext.PlayerNames(Optional.of(playerId), given);
    }

    /** Most earlier turns a smaller prompt carries ({@link #lean}). */
    public static final int LEAN_TURNS = 3;

    /**
     * This prompt made smaller for pacing's length step (roadmap item 25): its memories cut as
     * {@link TurnMemories#lean} cuts them and only the last {@link #LEAN_TURNS} earlier turns, the
     * rest as it is. A turn's input is most of its cost, so the prompt is what is made smaller.
     */
    public PlayerDialoguePrompt lean() {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories.lean(),
                recentTurns.subList(Math.max(0, recentTurns.size() - LEAN_TURNS), recentTurns.size()), actions,
                village, sheet, overheard, music, lingeringMood, dealings, playerInput, giftWindow, visitorCrouching, joinedResidents);
    }

    public PlayerDialoguePrompt {
        Objects.requireNonNull(joinedResidents);
        if (giftWindow && !playerInput) {
            throw new IllegalArgumentException("A gift window requires a direct player turn.");
        }
        Objects.requireNonNull(actions, "actions");
        Objects.requireNonNull(sheet, "sheet");
        village = Objects.requireNonNull(village, "village").map(JsonObject::deepCopy);
        music = Objects.requireNonNull(music, "music").map(JsonObject::deepCopy);
        Objects.requireNonNull(lingeringMood, "lingeringMood");
        dealings = Objects.requireNonNull(dealings, "dealings").map(JsonObject::deepCopy);
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(playerId, "playerId");
        if (playerInput) {
            input = ai.epic.minds.runtime.text.PlayerText.filtered(input);
        }
        PublishedDialogue.requireText(playerName, PublishedDialogue.MAX_PLAYER_NAME_CHARACTERS, "playerName");
        PublishedDialogue.requireText(input, PublishedDialogue.MAX_PLAYER_TEXT_CHARACTERS, "input");
        Objects.requireNonNull(memories, "memories");
        recentTurns = List.copyOf(recentTurns);
        for (ActorMemoryEntry memory : memories.remembered()) {
            if (!binding.memoryIdentity().equals(memory.memoryIdentity())) {
                throw new IllegalArgumentException("Memory belongs to a different character.");
            }
            if (memory.counterpart().filter(other -> !other.equals(playerId)).isPresent()) {
                throw new IllegalArgumentException("A memory of somebody else enters a prompt only as hearsay.");
            }
        }
        for (List<ActorMemoryEntry> ofOthers : List.of(memories.hearsay(), memories.bought())) {
            for (ActorMemoryEntry heard : ofOthers) {
                if (!binding.memoryIdentity().equals(heard.memoryIdentity())) {
                    throw new IllegalArgumentException("Memory belongs to a different character.");
                }
                if (heard.counterpart().filter(playerId::equals).isPresent()) {
                    throw new IllegalArgumentException("What a player told the character is not hearsay to that player.");
                }
            }
        }
        for (PublishedDialogue turn : recentTurns) {
            if (!binding.memoryIdentity().equals(turn.characterId())) {
                throw new IllegalArgumentException("Recent dialogue belongs to a different character.");
            }
        }
    }
}
