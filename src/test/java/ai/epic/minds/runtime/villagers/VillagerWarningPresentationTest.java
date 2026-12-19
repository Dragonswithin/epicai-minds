package ai.epic.minds.runtime.villagers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.minds.runtime.chat.MindsChatPresentation;
import ai.epic.villagers.api.*;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicesManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Public-contract delivery, refusal and close controls; no server, model or physical actor is constructed. */
final class VillagerWarningPresentationTest {
    private final JavaPlugin plugin = mock(JavaPlugin.class);
    private final Server server = mock(Server.class);
    private final ServicesManager services = mock(ServicesManager.class);
    private final PluginManager plugins = mock(PluginManager.class);
    private final EpicAiVillagersApi api = mock(EpicAiVillagersApi.class);
    private final VillagerWarningService warnings = mock(VillagerWarningService.class);
    private final VillagerWarningService.Registration registration = mock(VillagerWarningService.Registration.class);
    private final VillagerWarningDelivery receipt = mock(VillagerWarningDelivery.class);
    private final VillagerResidentProfile speaker = mock(VillagerResidentProfile.class);
    private final Player listener = mock(Player.class);
    private final UUID recipient = UUID.randomUUID();
    private VillagerWarningPresenter presenter;

    @BeforeEach void supportedOwner() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getServicesManager()).thenReturn(services);
        when(server.getPluginManager()).thenReturn(plugins);
        when(plugins.isPluginEnabled("EpicAI-Villagers")).thenReturn(true);
        when(services.load(EpicAiVillagersApi.class)).thenReturn(api);
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 0));
        when(api.warnings()).thenReturn(warnings);
        when(warnings.register(eq(VillagerWarningService.HOLDER), any())).thenAnswer(call -> {
            presenter = call.getArgument(1);
            return ApiResult.success(registration);
        });
        when(server.getPlayer(recipient)).thenReturn(listener);
        when(listener.getUniqueId()).thenReturn(recipient);
        when(listener.isOnline()).thenReturn(true);
        when(speaker.identityName()).thenReturn("Opal");
    }

    private VillagerLiteralWarning warning() {
        return new VillagerLiteralWarning(speaker, recipient, "Hey! That's not your house!");
    }

    private VillagerWarningPresentation install() {
        return VillagerWarningPresentation.install(plugin, MindsChatPresentation.defaults()).orElseThrow();
    }

    @Test void literalGoesOnlyToExactOffenderAndIsAcknowledgedAfterImmediateSendWithoutTalkPermission() {
        var owner = install();
        presenter.present(warning(), receipt);
        var component = ArgumentCaptor.forClass(Component.class);
        var order = inOrder(listener, receipt);
        order.verify(listener).isOnline();
        order.verify(listener).getUniqueId();
        order.verify(listener).sendMessage(component.capture());
        order.verify(receipt).delivered();
        assertEquals("* Opal: Hey! That's not your house!",
                PlainTextComponentSerializer.plainText().serialize(component.getValue()));
        verify(listener, never()).hasPermission(anyString());
        verify(server, never()).getOnlinePlayers();
        owner.close();
    }

    @Test void sendFailureLeavesReceiptUntouchedForTheOwnersStandaloneFallback() {
        install();
        doThrow(new IllegalStateException("No send accepted")).when(listener).sendMessage(any(Component.class));
        assertThrows(IllegalStateException.class, () -> presenter.present(warning(), receipt));
        verifyNoInteractions(receipt);
        verify(listener, times(1)).sendMessage(any(Component.class));
    }

    @Test void absentOfflineOrMismatchedRecipientIsNeverAcknowledged() {
        install();
        when(server.getPlayer(recipient)).thenReturn(null);
        presenter.present(warning(), receipt);
        when(server.getPlayer(recipient)).thenReturn(listener);
        when(listener.isOnline()).thenReturn(false);
        presenter.present(warning(), receipt);
        when(listener.isOnline()).thenReturn(true);
        when(listener.getUniqueId()).thenReturn(UUID.randomUUID());
        presenter.present(warning(), receipt);
        verifyNoInteractions(receipt);
        verify(listener, never()).sendMessage(any(Component.class));
    }

    @Test void replacementDisableAndWrongThreadCannotUseTheRetainedCallback() {
        install();
        when(server.isPrimaryThread()).thenReturn(false);
        presenter.present(warning(), receipt);
        when(server.isPrimaryThread()).thenReturn(true);
        when(services.load(EpicAiVillagersApi.class)).thenReturn(mock(EpicAiVillagersApi.class));
        presenter.present(warning(), receipt);
        when(services.load(EpicAiVillagersApi.class)).thenReturn(api);
        when(plugin.isEnabled()).thenReturn(false);
        presenter.present(warning(), receipt);
        verifyNoInteractions(listener, receipt);
    }

    @Test void closeIsOwnedAndIdempotentEvenWhenProviderCloseThrows() {
        var owner = install();
        doThrow(new IllegalStateException()).when(registration).close();
        assertThrows(IllegalStateException.class, owner::close);
        assertDoesNotThrow(owner::close);
        presenter.present(warning(), receipt);
        verify(registration, times(1)).close();
        verifyNoInteractions(listener, receipt);
    }

    @Test void missingOldOrRefusedServiceKeepsStandaloneBehavior() {
        when(services.load(EpicAiVillagersApi.class)).thenReturn(null);
        assertTrue(VillagerWarningPresentation.install(plugin, MindsChatPresentation.defaults()).isEmpty());
        when(services.load(EpicAiVillagersApi.class)).thenReturn(api);
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(5, 1));
        assertTrue(VillagerWarningPresentation.install(plugin, MindsChatPresentation.defaults()).isEmpty());
        verifyNoInteractions(warnings);
        when(api.apiVersion()).thenReturn(new VillagersApiVersion(6, 0));
        when(warnings.register(any(), any())).thenReturn(ApiResult.failure(ApiOutcome.CONFLICT, "owned", "Already owned"));
        assertTrue(VillagerWarningPresentation.install(plugin, MindsChatPresentation.defaults()).isEmpty());
        verifyNoInteractions(listener, receipt, registration);
    }
}
