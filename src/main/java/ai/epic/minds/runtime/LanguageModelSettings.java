package ai.epic.minds.runtime;

import ai.epic.minds.llm.ChatAdmissionLimits;
import ai.epic.minds.llm.ChatProviderSettings;
import ai.epic.minds.llm.ClaudeSettings;
import ai.epic.minds.llm.LocalChatSettings;
import ai.epic.minds.llm.ModelPricing;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Parses disabled or explicitly selected provider configuration without creating a client or
 * probing a model.
 *
 * <p>{@code inference.mode} selects one provider and only that provider's section is read. Disabled
 * mode never consults the environment. {@code local-chat} requires an explicit model identifier and
 * the server's key; {@code claude} requires a model and a Console API key. Each key is read from the
 * section's {@code api-key-file} when set and otherwise from a named variable. No legacy aliases, raw backend credentials,
 * automatic selection or fallback between providers exist. The resulting settings own an in-memory
 * credential until the plugin lifecycle ends. A Claude model's token prices come from
 * {@link ModelPricing#known} unless {@code inference.claude.pricing} states all four; a model this
 * build cannot price is refused, because the spend caps would otherwise be wrong.
 * {@code inference.claude.player-turn-model}, when set, names a second Claude model for a player's own
 * spoken turn ({@link ai.epic.minds.llm.PlayerTurnModel}); it shares the key, effort and limits and
 * must be a model with known prices. Resource comments
 * in {@code src/main/resources/config.yml} are the operator-facing contract.
 */
public record LanguageModelSettings(Optional<ChatProviderSettings> provider, Optional<java.util.UUID> smokeRunId,
                                    Optional<ChatProviderSettings> playerTurnProvider) {
    private static final int MAX_KEY_FILE_BYTES = 8_192;

    /** Settings with one model for every request. */
    public LanguageModelSettings(Optional<ChatProviderSettings> provider, Optional<java.util.UUID> smokeRunId) {
        this(provider, smokeRunId, Optional.empty());
    }

    public LanguageModelSettings {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(smokeRunId, "smokeRunId");
        Objects.requireNonNull(playerTurnProvider, "playerTurnProvider");
        if (playerTurnProvider.isPresent() && provider.filter(value -> value.label().equals("claude")).isEmpty())
            throw new IllegalArgumentException("A player-turn model applies only to explicitly selected Claude.");
        if(smokeRunId.isPresent() && provider.filter(value -> value.label().equals("claude")).isEmpty())
            throw new IllegalArgumentException("A smoke allowance applies only to explicitly selected Claude.");
    }

    public static LanguageModelSettings from(ConfigurationSection config, Function<String, String> environment) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(environment, "environment");
        String mode=text(config,"inference.mode","disabled");
        Optional<java.util.UUID> smoke=Optional.empty();
        if(mode.equals("claude")) {
            String id=text(config,"inference.claude.smoke-run-id","");
            if(!id.isEmpty()) {
                try {java.util.UUID run=java.util.UUID.fromString(id);if(!run.toString().equals(id))throw new IllegalArgumentException();smoke=Optional.of(run);}
                catch(IllegalArgumentException invalid){throw new IllegalArgumentException("inference.claude.smoke-run-id must be empty or a canonical run UUID.");}
            }
        }
        Optional<ChatProviderSettings> chosen = switch (mode) {
            case "disabled" -> Optional.empty();
            case "local-chat" -> Optional.of(local(config, environment));
            case "claude" -> Optional.of(claude(config, environment));
            default -> throw new IllegalArgumentException("inference.mode must be disabled, local-chat or claude.");
        };
        return new LanguageModelSettings(chosen, smoke, mode.equals("claude")
                ? playerTurn(config, (ClaudeSettings) chosen.orElseThrow()) : Optional.empty());
    }

    /**
     * The model for a player's own spoken turn, when {@code inference.claude.player-turn-model} names one
     * other than {@code inference.claude.model}. It must be a model this build knows the price of: the
     * stated {@code inference.claude.pricing} belongs to the ordinary model and is never applied to it.
     */
    private static Optional<ChatProviderSettings> playerTurn(ConfigurationSection config, ClaudeSettings ordinary) {
        String model = text(config, "inference.claude.player-turn-model", "");
        if (model.isEmpty() || model.equals(ordinary.modelId())) {
            return Optional.empty();
        }
        ModelPricing prices = ModelPricing.known(model).orElseThrow(() -> new IllegalArgumentException(
                "inference.claude.player-turn-model must be empty or a model this build knows the price of."));
        // Its own ceiling: on 2026-11-22 Sonnet spent all 2048 tokens thinking over a trade and its reply was cut off.
        return Optional.of(ordinary.withModel(model, prices, integer(config, "inference.claude.player-turn-max-tokens", 4096)));
    }

    private static LocalChatSettings local(ConfigurationSection config, Function<String, String> environment) {
        String section = "inference.local.";
        String key = key(config, section, "EPIC_AI_MINDS_LLM_API_KEY", environment);
        URI endpoint;
        try {
            endpoint = URI.create(text(config, section + "endpoint", "http://127.0.0.1:8080/v1/chat/completions"));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("inference.local.endpoint must be a valid local admission URI.");
        }
        return new LocalChatSettings(endpoint, text(config, section + "model", ""), key,
                admission(config, section, integer(config, section + "max-concurrent-requests", 1), 60),
                integer(config, section + "dialogue-max-tokens", 1024), integer(config, section + "summary-max-tokens", 128),
                Duration.ofSeconds(integer(config, section + "connect-timeout-seconds", 5)),
                integer(config, section + "max-response-bytes", 65_536));
    }

    private static ClaudeSettings claude(ConfigurationSection config, Function<String, String> environment) {
        String section = "inference.claude.";
        String key = key(config, section, "ANTHROPIC_API_KEY", environment);
        ClaudeSettings.Effort effort;
        try {
            effort = ClaudeSettings.Effort.valueOf(text(config, section + "effort", "low").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("inference.claude.effort must be low, medium, high, xhigh or max.");
        }
        Object fallback = config.get(section + "refusal-fallback", false);
        if (!(fallback instanceof Boolean refusalFallback)) {
            throw new IllegalArgumentException("inference.claude.refusal-fallback must be true or false.");
        }
        ClaudeSettings.Thinking thinking = switch (text(config, section + "thinking", "adaptive")) {
            case "adaptive" -> ClaudeSettings.Thinking.ADAPTIVE;
            case "disabled" -> ClaudeSettings.Thinking.DISABLED;
            default -> throw new IllegalArgumentException("inference.claude.thinking must be adaptive or disabled.");
        };
        Object caching = config.get(section + "prompt-caching", false);
        if (!(caching instanceof Boolean promptCaching)) {
            throw new IllegalArgumentException("inference.claude.prompt-caching must be true or false.");
        }
        String model = text(config, section + "model", "");
        return new ClaudeSettings(model, key, effort, refusalFallback,
                admission(config, section, integer(config, section + "max-concurrent-requests", 4), 30),
                integer(config, section + "dialogue-max-tokens", 2048), integer(config, section + "summary-max-tokens", 1024),
                Duration.ofSeconds(integer(config, section + "connect-timeout-seconds", 5)),
                integer(config, section + "max-response-bytes", 65_536), claudePricing(config, section, model),
                thinking, promptCaching);
    }

    /** Stated prices win; otherwise the model must be one this build knows the price of. */
    private static ModelPricing claudePricing(ConfigurationSection config, String section, String model) {
        String prices = section + "pricing.";
        if (!config.isConfigurationSection(section + "pricing")) {
            Optional<ModelPricing> known = ModelPricing.known(model);
            if (known.isEmpty() && !model.matches("[A-Za-z0-9._:@-]{1,128}")) {
                return ModelPricing.FREE; // ClaudeSettings rejects the malformed model with its own message.
            }
            return known.orElseThrow(() -> new IllegalArgumentException(
                    "inference.claude.pricing must give the token prices of model " + model
                            + ", which this build does not know."));
        }
        try {
            return ModelPricing.ofUsdPerMillionTokens(
                    price(config, prices + "input-usd-per-mtok"), price(config, prices + "output-usd-per-mtok"),
                    price(config, prices + "cache-write-usd-per-mtok"), price(config, prices + "cache-read-usd-per-mtok"));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("inference.claude.pricing needs four prices of 0..1000 USD per million tokens.");
        }
    }

    private static double price(ConfigurationSection config, String path) {
        if (!(config.get(path) instanceof Number number)) {
            throw new IllegalArgumentException(path + " must be a number.");
        }
        return number.doubleValue();
    }

    /** A short read during plugin enable; a relative path resolves from the server directory. */
    private static String key(ConfigurationSection config, String section, String defaultVariable,
                              Function<String, String> environment) {
        String file = text(config, section + "api-key-file", "");
        if (file.isBlank()) {
            return credential(config, section, defaultVariable, environment);
        }
        try {
            Path path = Path.of(file);
            if (Files.size(path) > MAX_KEY_FILE_BYTES) {
                throw new IOException("Key file is too large.");
            }
            return Files.readString(path).strip();
        } catch (IOException | InvalidPathException | SecurityException failure) {
            throw new IllegalArgumentException(section + "api-key-file cannot be read.");
        }
    }

    private static ChatAdmissionLimits admission(
            ConfigurationSection config, String section, int maxConcurrent, int defaultTimeoutSeconds) {
        return new ChatAdmissionLimits(maxConcurrent, integer(config, section + "queue-capacity", 8),
                Duration.ofSeconds(integer(config, section + "timeout-seconds", defaultTimeoutSeconds)),
                Duration.ofSeconds(integer(config, section + "queue-timeout-seconds", 10)));
    }

    private static String credential(ConfigurationSection config, String section, String defaultVariable,
            Function<String, String> environment) {
        String variable = text(config, section + "api-key-environment", defaultVariable);
        if (!variable.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) {
            throw new IllegalArgumentException(section + "api-key-environment must name an environment variable.");
        }
        String key = environment.apply(variable);
        if (key == null) {
            throw new IllegalArgumentException("The credential named by " + section + "api-key-environment is absent.");
        }
        return key;
    }

    private static String text(ConfigurationSection config, String path, String fallback) {
        Object value = config.get(path, fallback);
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(path + " must be text.");
        }
        return text;
    }

    private static int integer(ConfigurationSection config, String path, int fallback) {
        Object value = config.get(path, fallback);
        if (!(value instanceof Integer) && !(value instanceof Long)) {
            throw new IllegalArgumentException(path + " must be an integer.");
        }
        long number = ((Number) value).longValue();
        if (number < Integer.MIN_VALUE || number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(path + " is outside the integer range.");
        }
        return (int) number;
    }
}
