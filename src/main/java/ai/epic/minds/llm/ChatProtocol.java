package ai.epic.minds.llm;

/**
 * Translates {@link LanguageModelRequest} values to and from one provider's wire format.
 *
 * <p>{@link BoundedChatLanguageModel} owns admission, deadlines and cancellation and calls these
 * methods from its scheduler or transport threads. Spend admission also encodes the complete
 * request before dispatch to reserve its UTF-8 allowance, so implementations stay stateless, nonblocking
 * and free of HTTP. {@code encode} may throw {@link IllegalArgumentException} for a request the
 * provider cannot accept; nothing is then sent. {@code decode} turns every HTTP status and protocol
 * failure into a stable unavailable reason and never returns provider text it did not validate.
 * A runtime exception from {@code decode} is reported as {@code model_invalid_response}.
 */
public interface ChatProtocol {
    /** Builds one complete nonstreaming request body. */
    String encode(LanguageModelRequest request);

    /** Interprets one complete response correlated to {@code request}. */
    LanguageModelResult decode(LanguageModelRequest request, ChatTransport.Response response);
}
