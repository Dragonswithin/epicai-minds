package ai.epic.minds.runtime.chat;

import static org.junit.jupiter.api.Assertions.*;

import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;

/** Checks literal Adventure components and migration of earlier shipped chat markers. */
final class MindsChatPresentationTest {
    @Test void defaultsDistinguishOwnReplyEchoOverheardNoticeAndAuthoritativeConsentWithoutChangingWords() {
        var style = MindsChatPresentation.defaults();
        assertEquals(MindsChatPresentation.OverheardDisplay.OVER_HEAD_ONLY, style.overheardDisplay());
        String words = "13 dirt for 1 emerald. <red>This stays literal.</red>";
        var reply = style.resident("Louisa", "Visitor", words, false);
        assertEquals("* Louisa to Visitor: " + words, plain(reply));
        assertEquals(NamedTextColor.AQUA, reply.color());
        assertEquals(NamedTextColor.GOLD, reply.children().get(0).color());
        assertEquals(NamedTextColor.WHITE, reply.children().getLast().color());
        assertEquals("* Visitor to Louisa: Hello.", plain(style.playerEcho("Visitor", "Louisa", "Hello.", false)));
        assertTrue(plain(style.resident("Louisa", "Visitor", words, true)).startsWith("* [Overheard] "));
        var consent = style.critical("Right-click to agree to 13 dirt for 1 emerald.");
        assertEquals("* Right-click to agree to 13 dirt for 1 emerald.", plain(consent));
        assertEquals(TextDecoration.State.TRUE, consent.children().getLast().decoration(TextDecoration.BOLD));
        assertFalse(plain(consent).contains("\n"));
    }

    @Test void deployedShippedMarkersBecomeOneAquaStarForNoticesWarningsAndConsent() {
        var config = new MemoryConfiguration();
        config.set("chat.prefix", "[Minds]");
        config.set("chat.critical-prefix", "[Action]");
        var presentation = MindsChatPresentation.from(config);
        var opened = presentation.notice("Chat with Kate started.");
        assertEquals("* Chat with Kate started.", plain(opened));
        assertEquals(NamedTextColor.AQUA, opened.color());
        var warning = presentation.warning("Kate", "Look out!");
        assertEquals("* Kate: Look out!", plain(warning));
        assertEquals(NamedTextColor.AQUA, warning.color());
        var offer = presentation.critical("Give Kate one stone axe?");
        assertEquals("* Give Kate one stone axe?", plain(offer));
        assertEquals(NamedTextColor.AQUA, offer.color());
        assertEquals(TextDecoration.State.TRUE, offer.children().getLast().decoration(TextDecoration.BOLD));
    }

    @Test void everyColorAndMarkerIsConfigurableWithNamedOrHexColors() {
        var config = new MemoryConfiguration();
        for (String key : new String[]{"prefix-color", "resident-name-color", "resident-text-color", "own-echo-color",
                "overheard-color", "notice-color", "critical-color"}) { config.set("chat." + key, "#123456"); }
        config.set("chat.prefix", "[Talk]"); config.set("chat.overheard-prefix", "[Heard]");
        config.set("chat.critical-prefix", "[Confirm]"); config.set("chat.critical-bold", false);
        config.set("chat.overheard-display", "over-head only");
        var style = MindsChatPresentation.from(config);
        assertEquals("[Talk] [Confirm] Give 2 bread?", plain(style.critical("Give 2 bread?")));
        assertEquals("[Talk] [Heard] Exact words", plain(style.overheard("Exact words")));
        assertEquals("#123456", style.residentTextColor().asHexString());
        assertEquals("#123456", style.ownEchoColor().asHexString());
        assertEquals("#123456", style.overheardColor().asHexString());
        assertEquals("#123456", style.noticeColor().asHexString());
        assertEquals("#123456", style.criticalColor().asHexString());
        assertEquals("#123456", style.residentNameColor().asHexString());
        assertEquals("#123456", style.prefixColor().asHexString());
        assertEquals(TextDecoration.State.FALSE, style.critical("Consent").children().getLast().decoration(TextDecoration.BOLD));
        config.set("chat.overheard-display", "action bar");
        assertEquals(MindsChatPresentation.OverheardDisplay.OVER_HEAD_ONLY, MindsChatPresentation.from(config).overheardDisplay());
        config.set("chat.overheard-display", "chat");
        assertEquals(MindsChatPresentation.OverheardDisplay.OVER_HEAD_ONLY, MindsChatPresentation.from(config).overheardDisplay());
    }

    @Test void invalidConfigFailsClosedInsteadOfInjectingLinesOrSilentlyUsingAnotherSurface() {
        for (Object[] change : new Object[][]{{"prefix", "bad\nline"}, {"prefix", " "}, {"notice-color", "guess"},
                {"critical-bold", "maybe"}, {"overheard-display", "broadcast"}, {"caption-characters", 1000},
                {"caption-min-ticks", 0}, {"caption-characters-per-second", 0}, {"prefix", 3}}) {
            var config = new MemoryConfiguration(); config.set("chat." + change[0], change[1]);
            assertThrows(IllegalArgumentException.class, () -> MindsChatPresentation.from(config));
        }
    }

    @Test void literalOwnerWarningUsesTheSameConfigurableShapeWithoutChangingTheWords() {
        var config = new MemoryConfiguration();
        config.set("chat.prefix", "[Talk]");
        config.set("chat.resident-name-color", "green");
        config.set("chat.notice-color", "yellow");
        String literal = "Hey! That's not your house!";
        var shown = MindsChatPresentation.from(config).warning("Opal", literal);
        assertEquals("[Talk] Opal: " + literal, plain(shown));
        assertEquals(NamedTextColor.GREEN, shown.children().getFirst().color());
        assertEquals(NamedTextColor.YELLOW, shown.children().getLast().color());
    }

    private static String plain(net.kyori.adventure.text.Component line) {
        return PlainTextComponentSerializer.plainText().serialize(line);
    }
}
