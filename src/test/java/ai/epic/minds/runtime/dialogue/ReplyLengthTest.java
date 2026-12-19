package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

/** Soft guidance enters the existing request fitter; it never edits a model response or price. */
final class ReplyLengthTest {
    @Test void defaultsAndConfiguredTargetsAreTypedBoundedAndKeepTheHardCeiling() {
        var config = new YamlConfiguration();
        assertEquals(new ReplyLength(1, 2, 240), ReplyLength.from(config));
        config.set("dialogue.reply-max-sentences", 3);
        config.set("dialogue.reply-soft-characters", 400);
        assertEquals(new ReplyLength(1, 3, 400), ReplyLength.from(config));
        config.set("dialogue.reply-min-sentences", 4);
        assertThrows(IllegalArgumentException.class, () -> ReplyLength.from(config));
        config.set("dialogue.reply-min-sentences", "1");
        assertThrows(IllegalArgumentException.class, () -> ReplyLength.from(config));
        assertThrows(IllegalArgumentException.class, () -> new ReplyLength(1, 2, 1025));
        assertEquals(1024, LanguageModelRequest.MAX_DIALOGUE_TEXT_CHARACTERS);
    }

    @Test void actualConfiguredRoleChangesOnlyGuidanceAndPreservesWholeSourcesAndTokenLimit() {
        UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID();
        var binding = new ActorMemoryBindings(1).bind(actor, character);
        var resident = new VillagerMindContext(actor, character, "Opal", "carpenter", "female", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "unknown");
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), player, "PrivateAccount",
                "What is the complete price and how do I agree?", List.of(), List.of());
        var standard = PlayerDialogueGrounding.ground(prompt, resident);
        var configured = PlayerDialogueGrounding.ground(prompt, resident, new JsonObject(), ignored -> true, new ReplyLength(2, 3, 400));
        assertTrue(standard.instruction().contains("1 to 2 short sentences"));
        assertTrue(standard.instruction().contains("under about 240 characters"));
        assertTrue(configured.instruction().contains("2 to 3 short sentences"));
        assertTrue(configured.instruction().contains("under about 400 characters"));
        assertTrue(configured.instruction().contains("continue this configured range in detail"));
        assertTrue(configured.instruction().contains("price and consent terms whole; never truncate"));
        assertEquals(standard.context(), configured.context());
        assertEquals(standard.input(), configured.input());
        assertEquals(standard.history(), configured.history());
        assertEquals(standard.maxOutputTokens(), configured.maxOutputTokens());
        assertFalse(configured.instruction().contains("PrivateAccount"));
    }
}
