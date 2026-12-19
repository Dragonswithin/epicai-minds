package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.minds.llm.ChatAdmissionLimits;
import ai.epic.minds.llm.ClaudeSettings;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.llm.ModelPricing;
import ai.epic.minds.llm.ModelUsage;
import ai.epic.minds.llm.LanguageModelResult;
import ai.epic.minds.llm.LocalChatSettings;
import ai.epic.minds.llm.ChatProviderSettings;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.Test;

/** Real pure provider encoding; no HTTP, tokenizer, live DB or provider request. */
final class InferenceReservationTest {
    private static final ModelPricing PRICE = ModelPricing.known("claude-haiku-5-5").orElseThrow();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-17T17:00:00Z"), ZoneOffset.UTC);
    private final UUID actor = UUID.randomUUID();
    private final List<List<SpendTotal>> saved = new ArrayList<>();

    @Test
    void englishHistorySettingSchemaAndCacheWriteAreReservedBeforeDispatch() {
        for (boolean cached : List.of(false, true)) {
            ClaudeSettings settings = settings(cached);
            LanguageModelRequest request = request();
            long fullWireBytes = settings.protocol().encode(request).getBytes(StandardCharsets.UTF_8).length;
            long minimum = PRICE.worstCaseNanoUsd(fullWireBytes, settings.maxOutputTokens(request.intent()));
            InferenceBudget budget = budget(SpendLimits.unlimited(), settings);
            var admission = budget.admit(Optional.empty(), actor, request);
            assertTrue(admission.granted());
            admission.settle(null);
            long charged = saved.getLast().getFirst().nanoUsd();
            assertTrue(charged >= minimum, "Unknown usage must retain at least the full UTF-8/cache-write allowance");
        }
    }

    @Test
    void opaqueReceivedBytesUseTheSameUniformSpendBoundWithoutLanguageInterpretation() {
        // Spend-safety exception only: opaque valid bytes, not a language/dialogue fixture.
        byte[] received = {(byte) 0xf0, (byte) 0x9f, (byte) 0x94, (byte) 0x92,
                (byte) 0xe2, (byte) 0x80, (byte) 0x94, (byte) 0xc2, (byte) 0xa7};
        String opaque = new String(received, StandardCharsets.UTF_8).repeat(300);
        var settings = settings(true);
        var request = new LanguageModelRequest(actor, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "Speak in English.", "{}", opaque, 1);
        long bytes = settings.protocol().encode(request).getBytes(StandardCharsets.UTF_8).length;
        assertTrue(opaque.getBytes(StandardCharsets.UTF_8).length > opaque.length());
        var budget = budget(SpendLimits.unlimited(), settings);
        var admission = budget.admit(Optional.empty(), actor, request);
        assertTrue(admission.granted());
        admission.settle(null);
        assertTrue(saved.getFirst().getFirst().nanoUsd() >= PRICE.worstCaseNanoUsd(bytes,
                settings.maxOutputTokens(request.intent())));
    }

    @Test
    void fullWireCostAboveTheCapIsRefusedBeforeProviderAdmission() {
        ClaudeSettings settings = settings(true);
        LanguageModelRequest request = request();
        long minimum = PRICE.worstCaseNanoUsd(settings.protocol().encode(request)
                .getBytes(StandardCharsets.UTF_8).length, settings.maxOutputTokens(request.intent()));
        var limit = new SpendLimits.Limit(minimum - 1, minimum - 1, 60);
        var open = SpendLimits.unlimited();
        InferenceBudget budget = budget(new SpendLimits(limit, open.player(), open.actor(), false), settings);
        var admission = budget.admit(Optional.empty(), actor, request);
        assertFalse(admission.granted());
        assertEquals(Optional.of("spend_server_day"), admission.refusal());
        assertTrue(saved.isEmpty());
    }

    @Test
    void configuredCacheReadCannotBePricedBelowItsOwnPossibleMeasuredCost() {
        ModelPricing custom = new ModelPricing(10, 20, 30, 90);
        assertTrue(custom.worstCaseNanoUsd(100, 50) >= custom.costNanoUsd(ModelUsage.measured(0, 50, 0, 100)));
    }

    @Test
    void nonAsciiModelOutputIsReportedOnceWithoutFilteringOrLoggingItsWords() {
        List<String> logs = new ArrayList<>();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            public void publish(LogRecord record) { logs.add(record.getMessage()); }
            public void flush() { }
            public void close() { }
        });
        var settings = settings(false);
        var budget = new InferenceBudget(SpendLimits.unlimited(), List.of(), PRICE, settings::maxOutputTokens,
                settings.protocol()::encode, CLOCK, increments -> CompletableFuture.completedFuture(null), logger);
        var request = request();
        var result = LanguageModelResult.completed(request, "Hello \u2014 private model words.");
        var admission = budget.admit(Optional.empty(), actor, request);
        admission.settle(result); // Even a non-billed response must be reported.
        admission.settle(result);
        assertEquals("Hello \u2014 private model words.", result.text());
        assertEquals(1, logs.stream().filter(line -> line.contains("non-ASCII")).count());
        assertFalse(String.join(" ", logs).contains("private model words"));
    }

    @Test
    void repeatedFitProbesReserveNothingAndFinalAdmissionRechecksConcurrentSpend() {
        var settings = settings(true);
        var request = request();
        long cost = PRICE.worstCaseNanoUsd(settings.protocol().encode(request)
                .getBytes(StandardCharsets.UTF_8).length + 512L, settings.maxOutputTokens(request.intent()));
        var open = SpendLimits.unlimited();
        var limit = new SpendLimits.Limit(cost, cost, 1);
        var budget = budget(new SpendLimits(limit, open.player(), open.actor(), false), settings);
        for (int attempt = 0; attempt < 50; attempt++) {
            assertTrue(budget.fits(Optional.empty(), actor, request));
        }
        assertTrue(saved.isEmpty());
        var competing = budget.admit(Optional.empty(), actor, request);
        assertTrue(competing.granted(), "Pure probes consume neither money nor the one rate slot");
        assertFalse(budget.fits(Optional.empty(), actor, request));
        assertFalse(budget.admit(Optional.empty(), actor, request).granted(),
                "A previous successful probe cannot authorize admission after spend/rate changes");
        competing.release();
    }

    @Test
    void everyIntentReservesItsRealFormatSchemaAndConfiguredCeiling() {
        ClaudeSettings settings = settings(true);
        InferenceBudget budget = budget(SpendLimits.unlimited(), settings);
        for (LanguageModelRequest.Intent intent : LanguageModelRequest.Intent.values()) {
            var request = new LanguageModelRequest(actor, UUID.randomUUID(), intent,
                    "Only the requested character fact.", "{\"fact\":\"snow\\\"\\\\\"}", "A quoted \"question\"\nsnow", 1);
            long minimum = PRICE.worstCaseNanoUsd(settings.protocol().encode(request)
                    .getBytes(StandardCharsets.UTF_8).length, settings.maxOutputTokens(intent));
            var admission = budget.admit(Optional.empty(), actor, request);
            assertTrue(admission.granted());
            admission.settle(null);
            assertTrue(saved.getLast().getFirst().nanoUsd() >= minimum, intent.name());
        }
    }

    @Test
    void repeatedCachedRequestsStillReserveFreshWritesAndUnknownSettlementIsIdempotent() {
        ClaudeSettings settings = settings(true);
        var request = request();
        InferenceBudget budget = budget(SpendLimits.unlimited(), settings);
        var first = budget.admit(Optional.empty(), actor, request);
        first.settle(null);
        long charged = saved.getFirst().getFirst().nanoUsd();
        first.settle(null);
        assertEquals(1, saved.size());
        budget.admit(Optional.empty(), actor, request).settle(null);
        assertEquals(charged, saved.getLast().getFirst().nanoUsd(), "No cache-hit optimism on repeated payload");
    }

    @Test
    void encoderFailureAndNullNeverReserveDispatchOrLeakTheirPrivateDetail() {
        List<String> logs = new ArrayList<>();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            public void publish(LogRecord record) { logs.add(record.getMessage()); }
            public void flush() { }
            public void close() { }
        });
        for (boolean missing : List.of(false, true)) {
            var budget = new InferenceBudget(SpendLimits.unlimited(), List.of(), PRICE, intent -> 2048,
                    request -> { if (missing) { return null; } throw new IllegalArgumentException("private prompt/key detail"); },
                    CLOCK, increments -> { saved.add(increments); return CompletableFuture.completedFuture(null); }, logger);
            var admission = budget.admit(Optional.empty(), actor, request());
            assertFalse(admission.granted());
            assertEquals(Optional.of("spend_estimate_unavailable"), admission.refusal());
        }
        assertTrue(saved.isEmpty());
        assertFalse(String.join(" ", logs).contains("private"));
    }

    @Test
    void measuredUsageAndUnsentReleaseStayExactWhileTheLocalProviderStaysFree() {
        ClaudeSettings settings = settings(true);
        var budget = budget(SpendLimits.unlimited(), settings);
        var request = request();
        budget.admit(Optional.empty(), actor, request).release();
        assertTrue(saved.isEmpty());
        ModelUsage measured = ModelUsage.measured(100, 20, 80, 60);
        budget.admit(Optional.empty(), actor, request).settle(LanguageModelResult.completed(request, "Hello.").withUsage(measured));
        assertEquals(PRICE.costNanoUsd(measured), saved.getFirst().getFirst().nanoUsd());
        saved.clear();
        var local = new LocalChatSettings(URI.create("http://127.0.0.1:1234/v1/chat/completions"),
                "offline-only", "unused", new ChatAdmissionLimits(1, 0, Duration.ofSeconds(10), Duration.ofSeconds(1)),
                2048, 1024, Duration.ofSeconds(1), 131072);
        var localBudget = budget(SpendLimits.unlimited(), local);
        var admission = localBudget.admit(Optional.empty(), actor, request);
        assertTrue(admission.granted());
        admission.settle(null);
        assertTrue(saved.stream().flatMap(List::stream).allMatch(total -> total.nanoUsd() == 0));
    }

    private InferenceBudget budget(SpendLimits limits, ChatProviderSettings settings) {
        return new InferenceBudget(limits, List.of(), settings.pricing(), settings::maxOutputTokens, settings.protocol()::encode, CLOCK,
                increments -> { saved.add(increments); return CompletableFuture.completedFuture(null); },
                Logger.getAnonymousLogger());
    }

    private LanguageModelRequest request() {
        return new LanguageModelRequest(actor, UUID.randomUUID(), LanguageModelRequest.Intent.DIALOGUE,
                "Speak in character.", "{\"scene\":\"a forest\"}", "What happened in the village?", 128,
                List.of(new LanguageModelRequest.Turn(LanguageModelRequest.Speaker.PLAYER, "Earlier question. ".repeat(200)),
                        new LanguageModelRequest.Turn(LanguageModelRequest.Speaker.CHARACTER, "Earlier answer. ".repeat(200))),
                true, "{\"village\":\"" + "Village news. ".repeat(200) + "\"}");
    }

    private static ClaudeSettings settings(boolean cached) {
        return new ClaudeSettings("claude-haiku-5-5", "offline-unused-key", ClaudeSettings.Effort.LOW, false,
                new ChatAdmissionLimits(1, 0, Duration.ofSeconds(10), Duration.ofSeconds(1)),
                2048, 1024, Duration.ofSeconds(1), 131072).withPromptCaching(cached);
    }
}
