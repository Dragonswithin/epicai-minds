package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Last check on a model's reply before a resident says it: refuses a line that speaks as software.
 *
 * <p>{@link ResidentRolePrompt} tells the model to stay in character; this is the deterministic
 * backstop for when it does not. A reply is always refused when it says the speaker is an AI or a
 * model, or carries a UUID, which only an internal identifier can be. It is also refused when it
 * brings up, unprompted, a term the character cannot know: a language model, a prompt or its
 * instructions, a wire detail (JSON, the context field) or a model maker. Those terms are allowed
 * when the player's own message contains them, because a puzzled villager repeating a stranger's
 * odd word ("JSON? I don't follow you") is in character; the leak is saying it first.
 * {@link PlayerDialogueService} ends a refused turn unpublished with
 * {@code dialogue_reply_out_of_character}; nothing is retried or rewritten here.
 *
 * <p>The patterns are deliberately narrow: an ordinary word a villager might say, or a resident
 * who happens to share a name with a product, must not be silenced. They catch careless leaks, not
 * a determined paraphrase, and prove nothing about a reply's truth. This class is pure.
 */
public final class ReplyGuard {
    private static final List<Rule> RULES = List.of(
            new Rule("identifier", false, "\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b"),
            new Rule("self_as_ai", false, "\\b(?:as|i am|i'm|i’m|being) an? (?:ai|a\\.i\\.|artificial intelligence|"
                    + "language model|large language model|llm|chatbot|virtual assistant|ai assistant|ai model)\\b"),
            new Rule("model_talk", true, "\\b(?:large language model|language model|llm|chatbot|neural network|"
                    + "training data|ai assistant|ai model)\\b"),
            new Rule("prompt_talk", true, "\\b(?:system prompt|my prompt|my programming|my guidelines|"
                    + "role-?play(?:ing)?|out of character)\\b"),
            new Rule("wire_talk", true, "\\bjson\\b|\\bcontext field\\b|\"(?:text|input|context)\"\\s*:"),
            new Rule("maker", true, "\\b(?:anthropic|openai|chatgpt|gpt-?\\d)\\b"));

    private ReplyGuard() {
    }

    /**
     * Names the rule a reply breaks.
     *
     * @param reply the model's validated one-line text
     * @param playerInput the player's message this reply answers
     * @return a short rule name for diagnostics, or empty when the line may be spoken
     */
    public static Optional<String> violation(String reply, String playerInput) {
        Objects.requireNonNull(reply, "reply");
        String said = Objects.requireNonNull(playerInput, "playerInput").toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern.matcher(reply);
            while (matcher.find()) {
                if (!rule.echoAllowed || !said.contains(matcher.group().toLowerCase(Locale.ROOT))) {
                    return Optional.of(rule.name);
                }
            }
        }
        return Optional.empty();
    }

    /** {@code echoAllowed} rules pass a term the player's own message already used. */
    private record Rule(String name, boolean echoAllowed, Pattern pattern) {
        private Rule(String name, boolean echoAllowed, String expression) {
            this(name, echoAllowed, Pattern.compile(expression, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
        }
    }
}
