package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiResult;
import java.util.List;
import java.util.UUID;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Server-thread boundary for capturing nearby participants and publishing what they say.
 * Implementations read Villagers identity, Core binding and live Paper proximity/liveness;
 * capture must never create an actor or load a chunk. Sight opens a conversation and presence keeps
 * it: {@link #capture} asks that the resident can see the player, while {@link #captureOpen}
 * and {@link #presence} ask only that both are still there and within talking
 * distance, so a resident who steps out of view mid-talk still hears the next line. Publication
 * asks only that both are still there and within hearing, which is farther than talking distance:
 * a reply already asked for still reaches a player who has stepped back or whose resident has
 * walked on. Publication rechecks the exact target,
 * sends literal text at most once per invocation and returns true only after the server accepts
 * the send. It does not prove client receipt, attention, or crash-safe exactly-once delivery.
 * Presence is the cheaper repeating question of whether an open conversation can continue, and
 * {@link #permitted} the question asked once more before a conversation is remembered.
 *
 * <p>A conversation is heard. {@link #listeners} names the other players near
 * enough to hear it who hold the permission to talk with residents; {@link #said} shows them and
 * the speaker the player's line, and {@link #publish(DialogueTarget, String, List, java.util.Set)} the resident's reply. A
 * reply goes only to listeners named when it was asked for, so it can be composed for exactly
 * the ears that hear it.
 */
public interface PlayerDialoguePort {
    /** Current server tick for measuring an opening from the player's actual click, empty for adapters without a clock. */
    default OptionalInt currentServerTick() {
        return OptionalInt.empty();
    }

    /** True only for a current, visible crouch of this particular visitor. */
    default boolean seesPlayerCrouching(DialogueTarget target) { return false; }

    /** Captures the participants of a conversation about to open: the resident must see the player. */
    ApiResult<DialogueTarget> capture(UUID playerId, UUID entityId);

    /**
     * Captures the participants of a conversation that is already open: every check of
     * {@link #capture} except the resident's sight of the player. An implementation that cannot
     * tell the two apart answers as {@link #capture} does, which is only ever stricter.
     */
    default ApiResult<DialogueTarget> captureOpen(UUID playerId, UUID entityId) {
        return capture(playerId, entityId);
    }

    /**
     * Captures the participants for a line the resident heard before work it could not put down
     * carried it on: every check of {@link #captureOpen}, with hearing in place of talking
     * distance. An implementation that cannot tell answers as {@link #captureOpen} does.
     */
    default ApiResult<DialogueTarget> captureHeard(UUID playerId, UUID entityId) {
        return captureOpen(playerId, entityId);
    }

    /**
     * Sends the resident's reply to the player as one private line, if both are still the captured
     * participants and within hearing of each other.
     *
     * @return true only when the server accepted the send
     */
    boolean publish(DialogueTarget expected, String text);

    /**
     * As {@link #publish(DialogueTarget, String)}, and also shows the reply to those of
     * {@code listeners} who are still near enough to hear it. An implementation with nobody to
     * show it to sends the player's own line only.
     *
     * @param listeners the players who were in hearing when the reply was asked for
     * @return true only when the server accepted the send to the player being answered
     */
    default boolean publish(DialogueTarget expected, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
        return publish(expected, text);
    }

    /**
     * Publishes once. An audience-aware transport reports each other participant after their direct
     * reply has been sent. Overhead visibility alone never grants a participant's private history.
     */
    default boolean publish(DialogueTarget target, String text, List<UUID> listeners, Set<UUID> participants,
                            Consumer<UUID> privateRecipient) {
        return publish(target, text, listeners, participants);
    }

    /**
     * The players besides the speaker who would hear this conversation now: online, holding the
     * permission to talk with residents, and near the resident. Empty when nobody is, and when
     * that cannot be read.
     */
    default List<UUID> listeners(DialogueTarget target) {
        return List.of();
    }

    /** Shows the player's own line to the player and to those listeners; nothing is sent to anyone else. */
    default void said(DialogueTarget target, String text, List<UUID> listeners, java.util.Set<UUID> participants) {
    }

    /** Echoes the player's words and reports each other participant actually sent the private echo. */
    default void said(DialogueTarget target, String text, List<UUID> listeners, Set<UUID> participants,
                      Consumer<UUID> privateRecipient) {
        said(target, text, listeners, participants);
    }

    /** Whether an open conversation can continue, as read on the server thread. */
    enum Presence {
        /** Both participants are live and within dialogue distance. */
        PRESENT,
        /** The player is beyond dialogue distance or in another world. */
        OUT_OF_RANGE,
        /** The resident moved beyond the position where this player could still hear it. */
        RESIDENT_LEFT_RANGE,
        /** The player is offline. */
        PLAYER_GONE,
        /** The player is online and no longer holds the permission to talk with residents. */
        PLAYER_BARRED,
        /** The resident's body is dead, removed or no longer loaded. */
        RESIDENT_GONE,
        /** Nothing could be established this time; the caller ends nothing on this answer. */
        UNKNOWN
    }

    /** Reads whether the conversation with this target can continue, without capturing it anew. */
    Presence presence(DialogueTarget target);

    /** Player feet at admission or a sweep, on the server thread. An adapter may lack position evidence. */
    default java.util.Optional<ai.epic.core.api.WorldPosition> playerPosition(UUID playerId) {
        return java.util.Optional.empty();
    }

    /** Whether the current resident is still in range of the player's last known in-range position. */
    default boolean residentWithin(DialogueTarget target, ai.epic.core.api.WorldPosition previousPlayer) {
        return true;
    }

    /** Whether the public item registry identifies this canonical vanilla key as food. No inventory is read. */
    default boolean isFoodItem(String itemKey) { return false; }

    /** Whether this canonical key names a public item, independently of anyone's inventory. */
    default boolean isItem(String itemKey) { return false; }

    /**
     * Whether what this player said may still be sent to a model, asked before a conversation or a
     * stretch of one is remembered. False for a player who is online without the permission to talk
     * with residents, and whenever that cannot be read. A player who has left the server cannot be
     * asked and is answered true: each of their lines was admitted under the permission, and
     * {@link #presence} reports its loss within a sweep while they are still online.
     */
    default boolean permitted(UUID playerId) {
        return true;
    }

    /** The clicking player entered explicit private chat with the verified resident. Presentation may confirm this once. */
    default void opened(DialogueTarget target) { }

    /** Private acknowledgement when a click joins two residents' current conversation. */
    default void opened(DialogueTarget target, String companion) {
        notice(target.playerId(), "Chat with " + target.residentName() + " and " + companion + " started.");
    }

    /** Sends one original resident line only to its verified addressee, using ordinary private chat styling. */
    default boolean privateResidentReply(DialogueTarget target, String text) { return false; }

    /** Final gathering retirement; display-only state may drain accepted words or abort a replaced source. */
    default void ended(DialogueTarget target, String reason) { }

    /**
     * Tells the player, unmistakably, that their conversation with this resident has ended, so
     * that they stop talking to someone who is no longer listening (he missed a
     * resident ending the talk and kept speaking). Called once per ended talk the player took part
     * in, on the server thread, after any explanatory {@link #notice}.
     */
    default void chatEnded(DialogueTarget target) { }

    /** Sends a player one literal private status line; a player who has left is skipped. */
    void notice(UUID playerId, String text);
}
