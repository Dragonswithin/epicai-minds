package ai.epic.minds.llm;

/**
 * One validated chat provider: everything the plugin needs to compose a transport and a
 * {@link BoundedChatLanguageModel} without branching on which provider was selected.
 *
 * <p>Implementations hold an in-memory credential, create no client and contact nothing.
 * {@code inference.mode} selects at most one; there is no fallback from one to another.
 */
public sealed interface ChatProviderSettings permits LocalChatSettings, ClaudeSettings {
    /** The {@code inference.mode} value, safe to log. */
    String label();

    /** The provider's name for the model requests go to, safe to log and to store. */
    String modelId();

    ChatEndpoint chatEndpoint();

    ChatAdmissionLimits admission();

    ChatProtocol protocol();

    /** What this provider's model charges per token; {@link ModelPricing#FREE} for a local model. */
    ModelPricing pricing();

    /** The most tokens one request of this intent may generate, the bound a spend reservation uses. */
    int maxOutputTokens(LanguageModelRequest.Intent intent);
}
