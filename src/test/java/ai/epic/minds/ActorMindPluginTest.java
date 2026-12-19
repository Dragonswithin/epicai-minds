package ai.epic.minds;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import ai.epic.minds.runtime.ActorMindStartup;
import ai.epic.minds.runtime.DialogueInstallation;
import ai.epic.minds.runtime.villagers.VillagerWarningPresentation;
import java.lang.reflect.Field;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Offline checks for plugin shutdown ownership when earlier cleanup operations fail.
 *
 * <p>The plugin is a constructor-free Mockito object with only onDisable's real behavior.
 * Reflection injects already-owned mocks to exercise cleanup ordering and reference retirement;
 * no Paper enable, JDBC preparation, model, server, scheduler or network starts. Each owner must
 * receive one close attempt even after another fails, and repeating disable cannot close it again.
 * What the dialogue installation does with its own owners and tasks when it is closed is
 * {@code DialogueInstallationTest}'s to show.
 */
final class ActorMindPluginTest {
    @Test
    void aFailedDialogueCloseStillUnregistersAndStopsStartupExactlyOnce() throws ReflectiveOperationException {
        ActorMindPlugin plugin = mock(ActorMindPlugin.class, CALLS_REAL_METHODS);
        Server server = mock(Server.class);
        ServicesManager services = mock(ServicesManager.class);
        Logger logger = mock(Logger.class);
        DialogueInstallation conversations = mock(DialogueInstallation.class);
        VillagerWarningPresentation warnings = mock(VillagerWarningPresentation.class);
        ActorMindStartup startup = mock(ActorMindStartup.class);
        doReturn(server).when(plugin).getServer();
        doReturn(services).when(server).getServicesManager();
        doReturn(logger).when(plugin).getLogger();
        inject(plugin, "conversations", conversations);
        inject(plugin, "warningPresentation", warnings);
        inject(plugin, "startup", startup);
        // A mocked plugin runs no field initializer; the real one always owns this list.
        inject(plugin, "privateDeals", new java.util.ArrayList<>());
        doThrow(new IllegalStateException("private adapter failure")).when(conversations).close();

        assertDoesNotThrow(plugin::onDisable);

        InOrder cleanup = inOrder(conversations, warnings, services, startup);
        cleanup.verify(conversations).close();
        cleanup.verify(warnings).close();
        cleanup.verify(services).unregisterAll(plugin);
        cleanup.verify(startup).close();
        for (String name : new String[]{"conversations", "warningPresentation", "startup"}) {
            assertNull(field(name).get(plugin));
        }
        verify(logger).warning("EpicAI-Minds shutdown cleanup failed after all owners were attempted (IllegalStateException).");

        assertDoesNotThrow(plugin::onDisable);

        verifyNoMoreInteractions(conversations, warnings, startup, logger);
        verify(services, times(2)).unregisterAll(plugin);
    }

    @Test
    void registrationFailureStillInitiatesStartupCleanup() throws ReflectiveOperationException {
        ActorMindPlugin plugin = mock(ActorMindPlugin.class, CALLS_REAL_METHODS);
        Server server = mock(Server.class);
        ServicesManager services = mock(ServicesManager.class);
        Logger logger = mock(Logger.class);
        ActorMindStartup startup = mock(ActorMindStartup.class);
        doReturn(server).when(plugin).getServer();
        doReturn(services).when(server).getServicesManager();
        doReturn(logger).when(plugin).getLogger();
        inject(plugin, "startup", startup);
        // A mocked plugin runs no field initializer; the real one always owns this list.
        inject(plugin, "privateDeals", new java.util.ArrayList<>());
        doThrow(new NoClassDefFoundError("private provider type")).when(services).unregisterAll(plugin);

        assertDoesNotThrow(plugin::onDisable);

        verify(startup).close();
        assertNull(field("startup").get(plugin));
        verify(logger).warning("EpicAI-Minds shutdown cleanup failed after all owners were attempted (NoClassDefFoundError).");
    }

    private static void inject(ActorMindPlugin plugin, String name, Object owner) throws ReflectiveOperationException {
        field(name).set(plugin, owner);
    }

    private static Field field(String name) throws ReflectiveOperationException {
        Field field = ActorMindPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
