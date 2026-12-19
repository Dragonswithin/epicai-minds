package ai.epic.minds.llm;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable, actor-scoped input to EpicAI-Minds' optional language-model boundary.
 *
 * <p>Callers capture authorized context before creating a request; no live entity,
 * world, database handle, or executable tool enters this value. Actor identity and
 * request identity must survive completion so a caller can reject stale or foreign
 * output. Context and input remain untrusted source material, including for memory
 * summarization; model output is never authority to control an actor.
 *
 * <p>{@code instruction} is the system text. {@code history} holds earlier turns of the same
 * conversation, oldest first, as the provider's own conversation messages; the codecs append
 * the current turn after them, built from {@code context} and {@code input}. A history turn's
 * content is already in the wire form its caller chose. {@code actions} asks for a dialogue
 * reply that may also carry a {@link ProposedAction}; the caller's context says which actions are
 * possible, and the reply format then has the action fields. It is a dialogue-only flag.
 *
 * <p>{@code setting} is the part of a dialogue's context its caller vouches is the same for every
 * turn of the conversation and every player in it, as a JSON object, or empty. It is context like
 * any other: a codec puts it at the head of the turn's context, except that a Claude request with
 * prompt caching sends it once ahead of the history, where the next turn reads it from the cache
 * ({@code ClaudeMessagesCodec}). It is a dialogue-only part.
 *
 * <p>{@code prewarm} marks a dialogue request sent only to write the provider's prompt cache before a
 * player's first line (roadmap item 45): its role text, reply format and setting are those the first
 * turn will send, each codec asks for one output token, and its result is never shown, kept or
 * remembered. It is routed and priced as a player's own turn ({@link PlayerTurnModel#applies}), since
 * a cache serves only the model that wrote it. A provider that cannot cache refuses one. It is a
 * dialogue-only flag.
 *
 * <p>The character budget counts Java UTF-16 code units across instruction, history, setting,
 * context and input. It bounds retained prompt data, not tokenizer context. Output tokens
 * are the caller's visible-output budget. The local provider sends the smaller of this and
 * its own ceiling; the Claude provider sends its configured ceiling instead, because thinking
 * counts against that wire limit. Neither is a local tokenizer guarantee.
 * These limits are application bounds, independent of a selected model or device.
 */
public record LanguageModelRequest(
        UUID actorId,
        UUID requestId,
        Intent intent,
        String instruction,
        String context,
        String input,
        int maxOutputTokens,
        List<Turn> history,
        boolean actions,
        String setting,
        boolean prewarm
) {
    public static final int MAX_PROMPT_CHARACTERS = 32_768;
    public static final int MAX_INPUT_CHARACTERS = 8_192;
    public static final int MAX_OUTPUT_TOKENS = 4_096;
    /**
     * The longest dialogue text a provider may return and a consumer may publish, in UTF-16 units.
     * One limit for both, so no reply is paid for and then refused for its length.
     */
    public static final int MAX_DIALOGUE_TEXT_CHARACTERS = 1_024;
    /**
     * The longest name a {@link Intent#VILLAGE_NAME} request may return, in UTF-16 units: the most
     * the owner of villages stores for one.
     */
    public static final int MAX_NAME_CHARACTERS = 32;

    public LanguageModelRequest {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(instruction, "instruction");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(setting, "setting");
        history = List.copyOf(history);
        if (actions && intent != Intent.DIALOGUE) {
            throw new IllegalArgumentException("Only a dialogue request can offer actions.");
        }
        if (!setting.isEmpty() && intent != Intent.DIALOGUE) {
            throw new IllegalArgumentException("Only a dialogue request has a setting.");
        }
        if (prewarm && intent != Intent.DIALOGUE) {
            throw new IllegalArgumentException("Only a dialogue request can warm the prompt cache.");
        }
        if (input.isBlank()) {
            throw new IllegalArgumentException("Language-model input must not be blank.");
        }
        if (input.length() > MAX_INPUT_CHARACTERS) {
            throw new IllegalArgumentException("Language-model input exceeds the character budget.");
        }
        if (promptCharacters(instruction, setting, context, input, history) > MAX_PROMPT_CHARACTERS) {
            throw new IllegalArgumentException("Language-model prompt exceeds the character budget.");
        }
        if (maxOutputTokens < 1 || maxOutputTokens > MAX_OUTPUT_TOKENS) {
            throw new IllegalArgumentException("maxOutputTokens must be between 1 and " + MAX_OUTPUT_TOKENS + ".");
        }
        for (int index = 0; index < history.size(); index++) {
            // Providers require the conversation to alternate and the current turn to be the player's.
            if (history.get(index).speaker() != (index % 2 == 0 ? Speaker.PLAYER : Speaker.CHARACTER)) {
                throw new IllegalArgumentException("History alternates player and character turns, player first.");
            }
        }
        if (history.size() % 2 != 0) {
            throw new IllegalArgumentException("History ends with a character turn.");
        }
    }

    /** A request that is answered: not a cache pre-warm. */
    public LanguageModelRequest(UUID actorId, UUID requestId, Intent intent, String instruction, String context,
                                String input, int maxOutputTokens, List<Turn> history, boolean actions, String setting) {
        this(actorId, requestId, intent, instruction, context, input, maxOutputTokens, history, actions, setting, false);
    }

    /** This request sent only to write the prompt cache, its result unused ({@code prewarm}). */
    public LanguageModelRequest asPrewarm() {
        return new LanguageModelRequest(actorId, requestId, intent, instruction, context, input, maxOutputTokens,
                history, actions, setting, true);
    }

    /** A request whose context is all of this turn: no setting. */
    public LanguageModelRequest(UUID actorId, UUID requestId, Intent intent, String instruction, String context,
                                String input, int maxOutputTokens, List<Turn> history, boolean actions) {
        this(actorId, requestId, intent, instruction, context, input, maxOutputTokens, history, actions, "");
    }

    /** A request with no earlier turns. */
    public LanguageModelRequest(UUID actorId, UUID requestId, Intent intent, String instruction, String context,
                                String input, int maxOutputTokens) {
        this(actorId, requestId, intent, instruction, context, input, maxOutputTokens, List.of(), false);
    }

    /** A request with conversation history whose reply is speech only. */
    public LanguageModelRequest(UUID actorId, UUID requestId, Intent intent, String instruction, String context,
                                String input, int maxOutputTokens, List<Turn> history) {
        this(actorId, requestId, intent, instruction, context, input, maxOutputTokens, history, false);
    }

    /** The characters this request counts against {@link #MAX_PROMPT_CHARACTERS}. */
    public long promptCharacters() {
        return promptCharacters(instruction, setting, context, input, history);
    }

    /** What a request with these parts would count against {@link #MAX_PROMPT_CHARACTERS}. */
    public static long promptCharacters(String instruction, String setting, String context, String input,
                                        List<Turn> history) {
        long characters = (long) instruction.length() + setting.length() + context.length() + input.length();
        for (Turn turn : history) {
            characters += turn.content().length();
        }
        return characters;
    }

    /**
     * One earlier turn of the conversation.
     *
     * @param speaker who spoke
     * @param content the turn in the wire form its caller chose, never blank
     */
    public record Turn(Speaker speaker, String content) {
        public Turn {
            Objects.requireNonNull(speaker, "speaker");
            Objects.requireNonNull(content, "content");
            if (content.isBlank()) {
                throw new IllegalArgumentException("A history turn must not be blank.");
            }
        }
    }

    /** Who spoke a history turn: the provider's user role or its assistant role. */
    public enum Speaker {
        PLAYER,
        CHARACTER
    }

    /** Logical product work; it does not select GPU/NPU lanes or physical actors' actions. */
    public enum Intent {
        /** One spoken line, with an action when the request offers them. */
        DIALOGUE,
        /**
         * One bounded plain line of summary, for a caller of the mind service's general request.
         * The plugin's own dialogue remembers through {@link #CONVERSATION_MEMORY} instead.
         */
        MEMORY_SUMMARY,
        /** A character sheet: the named parts of a {@code PersonaSheet} instead of one line. */
        PERSONA,
        /** What a character takes away from a conversation: a {@code ConversationRecollection}. */
        CONVERSATION_MEMORY,
        /** What two residents say to each other and what each takes away: a {@code ResidentExchange}. */
        RESIDENT_EXCHANGE,
        /** A name for a village: one short plain line that is the name and nothing else. */
        VILLAGE_NAME
    }
}
