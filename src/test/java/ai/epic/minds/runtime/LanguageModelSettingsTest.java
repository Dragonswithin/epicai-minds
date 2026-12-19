package ai.epic.minds.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.ChatAdmissionLimits;
import ai.epic.minds.llm.ChatEndpoint;
import ai.epic.minds.llm.ClaudeSettings;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.LocalChatSettings;
import ai.epic.minds.llm.ModelPricing;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises explicit provider selection and connection/resource validation entirely in memory.
 * Environment lookup is injected and uses test-only credentials; tests create no client,
 * socket, provider process, Paper runtime or database connection.
 */
final class LanguageModelSettingsTest {
    @Test void smokeUuidIsExplicitValidatedAndOperatorClearDoesNotSelectAnotherRun() {
        MemoryConfiguration config=claudeConfig();
        var run=java.util.UUID.randomUUID();config.set("inference.claude.smoke-run-id",run.toString());
        assertEquals(java.util.Optional.of(run),LanguageModelSettings.from(config,key->"test-key").smokeRunId());
        config.set("inference.claude.smoke-run-id","");assertTrue(LanguageModelSettings.from(config,key->"test-key").smokeRunId().isEmpty());
        for(Object invalid:new Object[]{true,1,"not-a-uuid","1-1-1-1-1"}) {
            config.set("inference.claude.smoke-run-id",invalid);
            assertThrows(IllegalArgumentException.class,()->LanguageModelSettings.from(config,key->"test-key"));
        }
    }

    @Test
    void disabledDefaultNeverReadsCredentialsOrLegacyConfiguration() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("ollama.base-url", "http://127.0.0.1:4000/v1");
        config.set("inference.local.endpoint", "malformed inactive configuration");
        assertTrue(LanguageModelSettings.from(config, key -> {
            throw new AssertionError("Disabled mode must not look up credentials.");
        }).provider().isEmpty());
    }

    @Test
    void localProviderRequiresExplicitModelAndPublicAdmissionCredential() {
        MemoryConfiguration config = localConfig();
        var local = assertInstanceOf(LocalChatSettings.class, LanguageModelSettings.from(config, name -> {
            assertEquals("EPIC_AI_MINDS_LLM_API_KEY", name);
            return "offline-test-key";
        }).provider().orElseThrow());
        assertEquals(URI.create("http://127.0.0.1:8080/v1/chat/completions"), local.endpoint());
        assertEquals("fixture-model", local.modelId());
        assertEquals(Duration.ofSeconds(60), local.admission().timeout());
        assertEquals(8, local.admission().queueCapacity());
        assertEquals(1, local.admission().maxConcurrent());
        assertFalse(local.toString().contains(local.apiKey()));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> null));
        config.set("inference.local.model", "");
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
    }

    @Test
    void rejectsRemoteDnsRedirectAndManagementTargets() {
        for (String endpoint : new String[] {"https://example.org/v1/chat/completions",
                "http://localhost:8080/v1/chat/completions", "http://127.0.0.1:8080/admin/cancel",
                "http://127.0.0.1:8080/v1/chat/completions?target=other", "http://user@127.0.0.1:8080/v1/chat/completions",
                "http://127.0.0.1:0/v1/chat/completions", "http://127.0.0.1:8080/v1/chat/completions#fragment"}) {
            MemoryConfiguration config = localConfig();
            config.set("inference.local.endpoint", endpoint);
            assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        }
        MemoryConfiguration ipv6 = localConfig();
        ipv6.set("inference.local.endpoint", "http://[::1]:8080/v1/chat/completions");
        assertTrue(LanguageModelSettings.from(ipv6, name -> "test-key").provider().isPresent());
    }

    @Test
    void rejectsRetiredModesMalformedTypesAndCredentialInjection() {
        for (Object mode : new Object[] {"openai-compatible", "ollama", "local-auto", true}) {
            MemoryConfiguration config = localConfig();
            config.set("inference.mode", mode);
            assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        }
        for (Object bound : new Object[] {"8", 1.5, true, -1, 65, Long.MAX_VALUE}) {
            MemoryConfiguration config = localConfig();
            config.set("inference.local.queue-capacity", bound);
            assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        }
        MemoryConfiguration config = localConfig();
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "key\r\nHeader: injected"));
        config.set("inference.local.api-key-environment", "$(not-an-environment-name)");
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
    }

    @Test
    void deadlineTokenAndByteBoundsAreEnforced() {
        for (String setting : new String[] {"timeout-seconds", "queue-timeout-seconds", "connect-timeout-seconds",
                "dialogue-max-tokens", "summary-max-tokens", "max-response-bytes"}) {
            MemoryConfiguration config = localConfig();
            config.set("inference.local." + setting, 0);
            assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        }
        MemoryConfiguration config = localConfig();
        config.set("inference.local.timeout-seconds", 2);
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        config.set("inference.local.queue-timeout-seconds", 1);
        config.set("inference.local.connect-timeout-seconds", 1);
        config.set("inference.local.queue-capacity", 0);
        assertEquals(0, LanguageModelSettings.from(config, name -> "test-key").provider().orElseThrow()
                .admission().queueCapacity());
    }

    @Test
    void claudeProviderUsesItsOwnSectionAndNamedCredential() {
        MemoryConfiguration config = claudeConfig();
        config.set("inference.local.endpoint", "malformed inactive configuration");
        var claude = assertInstanceOf(ClaudeSettings.class, LanguageModelSettings.from(config, name -> {
            assertEquals("ANTHROPIC_API_KEY", name);
            return "offline-test-key";
        }).provider().orElseThrow());
        assertEquals("claude", claude.label());
        assertEquals("claude-opus-5-5", claude.modelId());
        assertEquals(ClaudeSettings.Effort.LOW, claude.effort());
        assertEquals(ClaudeSettings.Thinking.ADAPTIVE, claude.thinking());
        assertFalse(claude.refusalFallback(), "Off by default: the default model has no server-side fallback.");
        assertEquals(4, claude.admission().maxConcurrent());
        assertEquals(Duration.ofSeconds(30), claude.admission().timeout());
        assertEquals(2048, claude.dialogueTokens());
        assertEquals(1024, claude.summaryTokens());
        assertFalse(claude.toString().contains(claude.apiKey()));
        assertFalse(claude.chatEndpoint().toString().contains(claude.apiKey()));
    }

    @Test
    void aPlayerTurnModelIsOptionalSharesTheKeyAndMustHaveKnownPrices() {
        MemoryConfiguration config = claudeConfig();
        assertTrue(LanguageModelSettings.from(config, name -> "offline-test-key").playerTurnProvider().isEmpty());
        config.set("inference.claude.player-turn-model", "claude-opus-5-5");
        assertTrue(LanguageModelSettings.from(config, name -> "offline-test-key").playerTurnProvider().isEmpty(),
                "The ordinary model named again is no second model.");
        config.set("inference.claude.player-turn-model", "claude-sonnet-5-5");
        var settings = LanguageModelSettings.from(config, name -> "offline-test-key");
        var ordinary = assertInstanceOf(ClaudeSettings.class, settings.provider().orElseThrow());
        var spoken = assertInstanceOf(ClaudeSettings.class, settings.playerTurnProvider().orElseThrow());
        assertEquals("claude-opus-5-5", ordinary.modelId());
        assertEquals("claude-sonnet-5-5", spoken.modelId());
        assertEquals(ai.epic.minds.llm.ModelPricing.known("claude-sonnet-5-5").orElseThrow(), spoken.pricing());
        assertEquals(ordinary.apiKey(), spoken.apiKey());
        assertEquals(ordinary.effort(), spoken.effort());
        assertEquals(ordinary.admission(), spoken.admission());
        assertEquals(4096, spoken.dialogueTokens(), "Its own ceiling, above the ordinary model's 2048.");
        assertEquals(2048, ordinary.dialogueTokens());
        config.set("inference.claude.player-turn-model", "claude-unpriced-9");
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "offline-test-key"));
        config.set("inference.mode", "disabled");
        assertTrue(LanguageModelSettings.from(config, name -> "offline-test-key").playerTurnProvider().isEmpty());
    }

    @Test
    void claudeEndpointIsFixedTlsWithVersionAndOptionalFallbackHeaders() {
        MemoryConfiguration config = claudeConfig();
        ChatEndpoint endpoint = LanguageModelSettings.from(config, name -> "offline-test-key")
                .provider().orElseThrow().chatEndpoint();
        assertEquals(URI.create("https://api.anthropic.com/v1/messages"), endpoint.uri());
        assertEquals("offline-test-key", endpoint.headers().get("x-api-key"));
        assertEquals("2026-10-21", endpoint.headers().get("anthropic-version"));
        assertFalse(endpoint.headers().containsKey("anthropic-beta"));
        assertFalse(endpoint.headers().containsKey("Authorization"));

        config.set("inference.claude.refusal-fallback", true);
        assertEquals("server-side-fallback-2026-07-01", LanguageModelSettings.from(config, name -> "offline-test-key")
                .provider().orElseThrow().chatEndpoint().headers().get("anthropic-beta"));
    }

    @Test
    void promptCachingIsOffUnlessConfigured() {
        MemoryConfiguration config = claudeConfig();
        assertFalse(assertInstanceOf(ClaudeSettings.class, LanguageModelSettings.from(config, name -> "test-key")
                .provider().orElseThrow()).promptCaching());
        config.set("inference.claude.prompt-caching", true);
        assertTrue(assertInstanceOf(ClaudeSettings.class, LanguageModelSettings.from(config, name -> "test-key")
                .provider().orElseThrow()).promptCaching());
    }

    @Test
    void claudeSettingsRejectMissingCredentialModelAndBadValues() {
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(claudeConfig(), name -> null));
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(claudeConfig(), name -> "key\r\nX: y"));
        Object[][] invalid = {{"model", ""}, {"model", "bad model"}, {"effort", "turbo"}, {"effort", 1},
                {"thinking", "off"}, {"thinking", true},
                {"refusal-fallback", "yes"}, {"prompt-caching", "yes"}, {"max-concurrent-requests", 0}, {"max-concurrent-requests", 33},
                {"queue-capacity", 65}, {"timeout-seconds", 0}, {"dialogue-max-tokens", 0},
                {"summary-max-tokens", 4097}, {"max-response-bytes", 1}, {"api-key-environment", "a b"}};
        for (Object[] setting : invalid) {
            MemoryConfiguration config = claudeConfig();
            config.set("inference.claude." + setting[0], setting[1]);
            assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
        }
    }

    @Test
    void claudeKeyFileIsPreferredStrippedAndNeverReadsTheEnvironment(@TempDir Path directory) throws IOException {
        Path keyFile = Files.writeString(directory.resolve("claude-api-key"), "  file-test-key\n");
        MemoryConfiguration config = claudeConfig();
        config.set("inference.claude.api-key-file", keyFile.toString());
        var claude = assertInstanceOf(ClaudeSettings.class, LanguageModelSettings.from(config, name -> {
            throw new AssertionError("A configured key file must not consult the environment.");
        }).provider().orElseThrow());
        assertEquals("file-test-key", claude.apiKey());
    }

    @Test
    void claudeKeyFileFailuresStopStartupWithoutEchoingContents(@TempDir Path directory) throws IOException {
        MemoryConfiguration config = claudeConfig();
        config.set("inference.claude.api-key-file", directory.resolve("absent").toString());
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "env-key"));

        Path oversized = Files.writeString(directory.resolve("oversized"), "x".repeat(8_193));
        config.set("inference.claude.api-key-file", oversized.toString());
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "env-key"));

        Path malformed = Files.writeString(directory.resolve("malformed"), "SECRET key\r\nHeader: injected");
        config.set("inference.claude.api-key-file", malformed.toString());
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LanguageModelSettings.from(config, name -> "env-key"));
        assertFalse(failure.getMessage().contains("SECRET"));
    }

    @Test
    void theLocalServerTakesAsManyExchangesAsItHasSlotsAndItsKeyFromAFile(@TempDir Path directory) throws IOException {
        Path key = Files.writeString(directory.resolve("api-key"), "  file-key\n");
        MemoryConfiguration config = localConfig();
        config.set("inference.local.max-concurrent-requests", 4);
        config.set("inference.local.api-key-file", key.toString());
        var local = assertInstanceOf(LocalChatSettings.class, LanguageModelSettings.from(config, name -> {
            throw new AssertionError("A key file means the environment is never read.");
        }).provider().orElseThrow());
        assertEquals(4, local.admission().maxConcurrent(), "one for each llama-server slot");
        assertEquals("file-key", local.apiKey());
        config.set("inference.local.api-key-file", directory.resolve("missing").toString());
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> LanguageModelSettings.from(config, name -> "env-key"));
        assertEquals("inference.local.api-key-file cannot be read.", missing.getMessage());
    }

    @Test
    void claudeModelsArePricedFromTheBuiltInTableOrFromAllFourConfiguredPrices() {
        var builtIn = assertInstanceOf(ClaudeSettings.class,
                LanguageModelSettings.from(claudeConfig(), name -> "test-key").provider().orElseThrow());
        assertEquals(ModelPricing.known("claude-opus-5-5").orElseThrow(), builtIn.pricing());
        assertEquals(2048, builtIn.maxOutputTokens(LanguageModelRequest.Intent.DIALOGUE));
        assertEquals(1024, builtIn.maxOutputTokens(LanguageModelRequest.Intent.MEMORY_SUMMARY));

        MemoryConfiguration unknown = claudeConfig();
        unknown.set("inference.claude.model", "claude-next-9");
        IllegalArgumentException unpriced = assertThrows(IllegalArgumentException.class,
                () -> LanguageModelSettings.from(unknown, name -> "test-key"));
        assertTrue(unpriced.getMessage().contains("inference.claude.pricing"), unpriced.getMessage());

        unknown.set("inference.claude.pricing.input-usd-per-mtok", 1);
        unknown.set("inference.claude.pricing.output-usd-per-mtok", 5.0);
        unknown.set("inference.claude.pricing.cache-write-usd-per-mtok", 1.25);
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(unknown, name -> "test-key"),
                "A partly stated price list is refused.");
        unknown.set("inference.claude.pricing.cache-read-usd-per-mtok", 0.1);
        var configured = assertInstanceOf(ClaudeSettings.class,
                LanguageModelSettings.from(unknown, name -> "test-key").provider().orElseThrow());
        assertEquals(new ModelPricing(1_000, 5_000, 1_250, 100), configured.pricing());

        MemoryConfiguration blank = claudeConfig();
        blank.set("inference.claude.model", "");
        IllegalArgumentException noModel = assertThrows(IllegalArgumentException.class,
                () -> LanguageModelSettings.from(blank, name -> "test-key"));
        assertFalse(noModel.getMessage().contains("pricing"), "A missing model is reported as a missing model.");
    }

    @Test
    void thinkingCanBeTurnedOffExceptAtTheTwoHighestEfforts() {
        MemoryConfiguration config = claudeConfig();
        config.set("inference.claude.thinking", "disabled");
        var off = assertInstanceOf(ClaudeSettings.class,
                LanguageModelSettings.from(config, name -> "test-key").provider().orElseThrow());
        assertEquals(ClaudeSettings.Thinking.DISABLED, off.thinking());

        config.set("inference.claude.effort", "max");
        assertThrows(IllegalArgumentException.class, () -> LanguageModelSettings.from(config, name -> "test-key"));
    }

    @Test
    void thePackagedConfigurationSelectsHaikuWhenClaudeIsEnabled() throws IOException {
        org.bukkit.configuration.file.YamlConfiguration packaged;
        try (java.io.InputStreamReader reader = new java.io.InputStreamReader(
                LanguageModelSettingsTest.class.getResourceAsStream("/config.yml"),
                java.nio.charset.StandardCharsets.UTF_8)) {
            packaged = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(reader);
        }
        assertTrue(LanguageModelSettings.from(packaged, name -> null).provider().isEmpty(),
                "Inference ships disabled.");
        packaged.set("inference.mode", "claude");
        var claude = assertInstanceOf(ClaudeSettings.class,
                LanguageModelSettings.from(packaged, name -> "test-key").provider().orElseThrow());
        assertEquals("claude-haiku-5-5", claude.modelId());
        assertEquals(ModelPricing.known("claude-haiku-5-5").orElseThrow(), claude.pricing());
        assertEquals(ClaudeSettings.Thinking.ADAPTIVE, claude.thinking());
        assertFalse(claude.refusalFallback());
    }

    @Test
    void theLocalProviderIsFreeAndReportsItsOutputCeilings() {
        var local = assertInstanceOf(LocalChatSettings.class,
                LanguageModelSettings.from(localConfig(), name -> "offline-test-key").provider().orElseThrow());
        assertEquals(ModelPricing.FREE, local.pricing());
        assertEquals(1024, local.maxOutputTokens(LanguageModelRequest.Intent.DIALOGUE));
        assertEquals(128, local.maxOutputTokens(LanguageModelRequest.Intent.MEMORY_SUMMARY));
    }

    private static MemoryConfiguration claudeConfig() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("inference.mode", "claude");
        config.set("inference.claude.model", "claude-opus-5-5");
        return config;
    }

    private static MemoryConfiguration localConfig() {
        MemoryConfiguration config = new MemoryConfiguration();
        config.set("inference.mode", "local-chat");
        config.set("inference.local.model", "fixture-model");
        return config;
    }
}
