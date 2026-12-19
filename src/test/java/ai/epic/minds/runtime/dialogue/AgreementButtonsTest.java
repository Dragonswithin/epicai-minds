package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.minds.runtime.chat.MindsChatPresentation;
import io.papermc.paper.connection.PlayerCommonConnection;
import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Real Adventure CUSTOM component transport and ephemeral click lifecycle, without any transfer/provider. */
final class AgreementButtonsTest {
    private final Server server = mock(Server.class);
    private final Player player = mock(Player.class);
    private final UUID playerId = UUID.randomUUID(), offerId = UUID.randomUUID();
    private final DialogueTarget target = new DialogueTarget(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            playerId, "Visitor", "Opal");
    private final ResidentActionPort.Ask ask = ask(2);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-17T20:00:00Z"));
    private final Clock clock = mock(Clock.class);
    private final AtomicBoolean current = new AtomicBoolean(true), enabled = new AtomicBoolean(true);
    private final List<AgreementButtons.Decision> answered = new ArrayList<>();
    private final AgreementButtons buttons = new AgreementButtons(server, enabled::get,
            MindsChatPresentation.defaults(), clock);

    private ResidentActionPort.Ask ask(int emeralds) {
        return new ResidentActionPort.Ask(target.actorId(), target.characterId(), playerId, ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack("minecraft:emerald", emeralds)));
    }

    private AgreementButtons.Offer offer() { return new AgreementButtons.Offer(offerId, target, ask, now.get().plusSeconds(30), Optional.empty()); }
    private boolean show() { return buttons.show(offer(), ignored -> current.get(), answered::add); }
    private boolean click(boolean agree) { return buttons.click(player, AgreementButtons.key(offerId, agree)); }

    @BeforeEach void livePrivateRecipient() {
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getPlayer(playerId)).thenReturn(player);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(true);
        when(clock.instant()).thenAnswer(ignored -> now.get());
    }

    @Test void exactTermsAndBothButtonsUseCustomEventsNeverCommandOrTypedChatTransport() {
        var bread = new ResidentActionPort.Ask(target.actorId(), target.characterId(), playerId, ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack("minecraft:bread", 2)));
        var offer = new AgreementButtons.Offer(offerId, target, bread, now.get().plusSeconds(30), Optional.empty());
        assertTrue(buttons.show(offer, ignored -> true, answered::add));
        var line = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(line.capture());
        assertEquals("* Give Opal 2 loaves of bread from your inventory? [Agree] [Decline]",
                PlainTextComponentSerializer.plainText().serialize(line.getValue()));
        assertEquals(List.of(ClickEvent.custom(AgreementButtons.key(offerId, true)),
                ClickEvent.custom(AgreementButtons.key(offerId, false))), clicks(line.getValue()));
        assertTrue(answered.isEmpty(), "Showing or wording the offer grants nothing");
        assertFalse(buttons.click(player, Key.key("minecraft", "say/agreed")));
        verify(server, never()).getOnlinePlayers();
    }

    @Test void aGroundEligibleGiftShowsOneAlternativeOnItsOriginalNativeOffer() {
        var bread = new ResidentActionPort.Ask(target.actorId(), target.characterId(), playerId, ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), List.of(new ResidentActionPort.Stack("minecraft:bread", 2)));
        var original = new AgreementButtons.Offer(offerId, target, bread, now.get().plusSeconds(30), Optional.empty(), true);
        assertTrue(buttons.show(original, ignored -> true, answered::add));
        var sent = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(sent.capture());
        var prompt = sent.getValue();
        assertEquals("* Agree to give Opal 2 loaves of bread from your inventory, or drop that amount near Opal instead. [Agree] [Decline]",
                PlainTextComponentSerializer.plainText().serialize(prompt));
        assertEquals(List.of(ClickEvent.custom(AgreementButtons.key(offerId, true)),
                ClickEvent.custom(AgreementButtons.key(offerId, false))), clicks(prompt));
        assertTrue(answered.isEmpty());
        assertTrue(click(true));
        assertFalse(buttons.show(original, ignored -> true, answered::add));
        verify(player, times(1)).sendMessage(any(Component.class));
    }

    @Test void nativePlayerPacketAcceptsOnceAndCannotReplayEvenIfTheSameOfferIsShownAgain() {
        AgreementButtons.Offer original = offer();
        assertTrue(buttons.show(original, ignored -> true, answered::add));
        var connection = mock(PlayerGameConnection.class);
        when(connection.getPlayer()).thenReturn(player);
        var event = mock(PlayerCustomClickEvent.class);
        when(event.getCommonConnection()).thenReturn(connection);
        when(event.getIdentifier()).thenReturn(AgreementButtons.key(offerId, true));
        buttons.onCustomClick(event); buttons.onCustomClick(event);
        assertEquals(List.of(new AgreementButtons.Decision(original, true)), answered);
        assertFalse(buttons.show(original, ignored -> true, answered::add));
    }

    @Test void wrongPlayerOrConnectionCannotConsumeTheOriginalPlayersOffer() {
        assertTrue(show());
        Player other = mock(Player.class);
        when(other.getUniqueId()).thenReturn(UUID.randomUUID());
        assertFalse(buttons.click(other, AgreementButtons.key(offerId, true)));
        var event = mock(PlayerCustomClickEvent.class);
        when(event.getCommonConnection()).thenReturn(mock(PlayerCommonConnection.class));
        buttons.onCustomClick(event);
        assertTrue(click(true)); assertEquals(1, answered.size());
    }

    @Test void malformedIdentifierOrRebindingAnExistingIdCannotReplaceItsOriginalTerms() {
        assertTrue(show());
        assertFalse(buttons.click(player, Key.key("epicai-minds", "agreement/1-1-1-1-1/agree")));
        assertFalse(buttons.click(player, Key.key("epicai-minds", "agreement/" + offerId + "/agree/again")));
        UUID otherPlayer = UUID.randomUUID();
        var otherTarget = new DialogueTarget(target.actorId(), target.characterId(), target.entityId(), otherPlayer, "Other", "Opal");
        var otherAsk = new ResidentActionPort.Ask(target.actorId(), target.characterId(), otherPlayer, ResidentActionPort.Kind.TAKE,
                Optional.empty(), Optional.empty(), List.of(), ask.playerGives());
        assertFalse(buttons.show(new AgreementButtons.Offer(offerId, otherTarget, otherAsk, now.get().plusSeconds(30), Optional.empty()),
                ignored -> true, answered::add));
        assertTrue(click(true)); assertEquals(1, answered.size());
    }

    @Test void replacingAnUnansweredOfferRevokesItsOldButtonBeforeTheNewOneIsShown() {
        assertTrue(show());
        UUID replacement = UUID.randomUUID();
        var next = new AgreementButtons.Offer(replacement, target, ask(3), now.get().plusSeconds(30), Optional.empty());
        assertTrue(buttons.show(next, ignored -> true, answered::add));
        assertFalse(click(true));
        assertFalse(show(), "A replaced offer cannot be brought back with its earlier button");
        assertTrue(buttons.click(player, AgreementButtons.key(replacement, false)));
        assertEquals(List.of(new AgreementButtons.Decision(next, false)), answered);
    }

    @Test void exactPriceCannotBeReplacedUnderAnAlreadyDisplayedIdAndAChangedOwnerReadRefusesBeforeDispatch() {
        var price = new AtomicReference<>(ask);
        assertTrue(buttons.show(offer(), offered -> offered.ask().equals(price.get()), answered::add));
        price.set(ask(3));
        assertFalse(buttons.show(new AgreementButtons.Offer(offerId, target, ask(3), now.get().plusSeconds(30), Optional.empty()),
                ignored -> true, answered::add));
        assertFalse(click(true)); assertTrue(answered.isEmpty());
        price.set(ask);
        assertFalse(click(true), "A price mismatch cannot be revived by changing back");
    }

    @Test void paidInformationDisplaysOnlyItsGivenSubjectNameAndExactCodePriceBeforeConsent() {
        var information = new PaidTalk.Offer(UUID.randomUUID(), "Rowan", 1, 2, java.time.Instant.EPOCH);
        var sale = new AgreementButtons.Offer(offerId, target, ask, now.get().plusSeconds(30), Optional.of(information));
        assertTrue(buttons.show(sale, ignored -> true, answered::add));
        var line = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(line.capture());
        String shown = PlainTextComponentSerializer.plainText().serialize(line.getValue());
        assertEquals("* Opal asks you for 2 emeralds for what it knows of Rowan. "
                + "Choose before this offer expires: [Agree] [Decline]", shown);
        assertFalse(shown.contains(information.about().toString()));
        assertThrows(IllegalArgumentException.class, () -> new AgreementButtons.Offer(UUID.randomUUID(), target,
                ask(3), now.get().plusSeconds(30), Optional.of(information)));
        assertTrue(answered.isEmpty(), "An offer never unlocks the paid information");
    }

    @Test void declinedReplacedRevokedAndClosedOffersCannotMoveToAnotherConversation() {
        assertTrue(show()); assertTrue(click(false)); assertFalse(click(true));
        assertFalse(answered.getFirst().agreed());
        UUID replacement = UUID.randomUUID();
        var next = new AgreementButtons.Offer(replacement, target, ask, now.get().plusSeconds(30), Optional.empty());
        assertTrue(buttons.show(next, ignored -> true, answered::add));
        buttons.revoke(playerId);
        assertFalse(buttons.click(player, AgreementButtons.key(replacement, true)));
        assertFalse(buttons.show(next, ignored -> true, answered::add));
        buttons.close(); assertFalse(show());
    }

    @Test void unavailableReplacedBodyAndLostPermissionNeverReachTheOwner() {
        assertTrue(show());
        when(player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(false);
        assertFalse(click(true));
        when(player.hasPermission(PaperPlayerDialogue.TALK_PERMISSION)).thenReturn(true);
        current.set(false); // Exact body/character/world or original terms no longer match the capture.
        assertFalse(click(true));
        current.set(true); assertFalse(click(true));
        assertTrue(answered.isEmpty());
    }

    @Test void expiryClockRollbackAndUnreasonablyLongLifetimeAreFailClosed() {
        assertTrue(show());
        now.set(now.get().plusSeconds(30));
        assertFalse(click(true));
        assertFalse(buttons.show(new AgreementButtons.Offer(UUID.randomUUID(), target, ask, now.get().plusSeconds(61), Optional.empty()),
                ignored -> true, answered::add));
        var second = new AgreementButtons.Offer(UUID.randomUUID(), target, ask, now.get().plusSeconds(30), Optional.empty());
        assertTrue(buttons.show(second, ignored -> true, answered::add));
        now.set(now.get().minusSeconds(1));
        assertFalse(buttons.click(player, AgreementButtons.key(second.id(), true)));
        assertTrue(answered.isEmpty());
    }

    @Test void failedOrUnknownOwnerDispatchIsConsumedBeforeCallbackAndIsNeverRetried() {
        assertTrue(buttons.show(offer(), ignored -> true, decision -> { throw new IllegalStateException("unknown reply"); }));
        assertThrows(IllegalStateException.class, () -> click(true));
        assertFalse(click(true));
        assertFalse(buttons.show(offer(), ignored -> true, answered::add));
        assertTrue(answered.isEmpty());
    }

    @Test void failedDisplayUnknownGuardWrongThreadAndDisabledOwnerCannotCreateAuthority() {
        assertFalse(buttons.show(offer(), ignored -> { throw new IllegalStateException(); }, answered::add));
        doThrow(new IllegalStateException()).when(player).sendMessage(any(Component.class));
        assertFalse(show()); assertFalse(click(true));
        when(server.isPrimaryThread()).thenReturn(false);
        assertFalse(show()); assertFalse(click(true));
        when(server.isPrimaryThread()).thenReturn(true); enabled.set(false);
        assertFalse(show()); assertFalse(click(true));
    }

    @Test void mismatchedPlayerCharacterOrMerchantTermsCannotBePresentedAsAChatAgreement() {
        var other = new DialogueTarget(target.actorId(), UUID.randomUUID(), target.entityId(), playerId, "Visitor", "Opal");
        assertThrows(IllegalArgumentException.class, () -> new AgreementButtons.Offer(offerId, other, ask, now.get(), Optional.empty()));
        var trade = new ResidentActionPort.Ask(target.actorId(), target.characterId(), playerId, ResidentActionPort.Kind.TRADE,
                Optional.empty(), Optional.empty(), List.of(new ResidentActionPort.Stack("minecraft:bread", 1)), ask.playerGives());
        assertThrows(IllegalArgumentException.class, () -> new AgreementButtons.Offer(offerId, target, trade, now.get(), Optional.empty()));
    }

    private static List<ClickEvent<?>> clicks(Component component) {
        List<ClickEvent<?>> found = new ArrayList<>();
        if (component.clickEvent() != null) { found.add(component.clickEvent()); }
        for (Component child : component.children()) { found.addAll(clicks(child)); }
        return found;
    }
}
