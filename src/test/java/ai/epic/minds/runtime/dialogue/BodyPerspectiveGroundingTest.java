package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.ActorPose;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** User-reported crawling-resident case; construction controls, not a captured historical prompt or model evaluation. */
final class BodyPerspectiveGroundingTest {
    @Test
    void crawlingBelongsExplicitlyToTheResidentAndDoesNotDescribeThePlayersBody() {
        var request = request(ActorPose.CRAWLING, 20);
        var context = JsonParser.parseString(request.context()).getAsJsonObject();
        var observed = context.getAsJsonObject("you_sense");
        assertTrue(observed.has("body_subject"), "Physical observations need an explicit subject before dispatch");
        assertEquals("you, the resident speaking", observed.get("body_subject").getAsString());
        assertEquals("crawling", observed.getAsJsonObject("condition").get("pose").getAsString());
        assertFalse(context.get("speaking_with").toString().contains("crawling"));
        assertFalse(context.has("player_pose"), "No player posture was captured; do not invent one");
        assertFalse(request.context().contains("flower pot"), "A crawling pose does not establish its cause");
        assertFalse(request.context().contains("trapped"));
        assertFalse(request.context().contains("InterfaceAccount"), "Account names never enter model context");
    }

    @Test
    void ownInjuryAndLowPostureHaveAnExplicitPerspectiveRuleWithoutInventingTheirCause() {
        var request = request(ActorPose.CRAWLING, 4);
        var condition = JsonParser.parseString(request.context()).getAsJsonObject()
                .getAsJsonObject("you_sense").getAsJsonObject("condition");
        assertEquals(4, condition.get("health").getAsDouble());
        assertTrue(request.instruction().contains("Your posture, hunger and wounds are yours, not the player's."));
        assertTrue(request.instruction().contains("do not invent what caused it"));
    }

    @Test
    void choosingAnActionDoesNotClaimAPathOrMovementBeforeTheOwnerReportsIt() {
        var resident = new VillagerMindContext(UUID.randomUUID(), UUID.randomUUID(), "Louisa", "resident", "unknown",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "activity_not_captured");
        String role = ResidentRolePrompt.system(resident, true);
        assertFalse(role.contains("say you are doing something unless you set its action"),
                "Selecting a proposal is not evidence of accepted physical execution");
        assertTrue(role.contains("An action is a request, not proof of a clear path or movement already under way."));
    }

    @Test
    void bothRoleBranchesDistinguishFutureIntentFromRouteAndNoActionMeansNoLaterPromise() {
        var resident = new VillagerMindContext(UUID.randomUUID(), UUID.randomUUID(), "Louisa", "resident", "unknown",
                "home", "STANDARD", Optional.empty(), ApiOutcome.UNAVAILABLE, "not_captured");
        for (boolean actions : List.of(false, true)) {
            String role = ResidentRolePrompt.system(resident, actions);
            assertTrue(role.contains("A movement request or acceptance is not a certified route or arrival."));
            assertTrue(role.contains("say only what you intend to try"));
        }
        assertTrue(ResidentRolePrompt.system(resident, false).contains("Do not promise future movement either"));
        assertTrue(request(ActorPose.CRAWLING, 20).context().contains("new_movement_proposed_in_this_reply"));
    }

    private ai.epic.minds.llm.LanguageModelRequest request(ActorPose pose, double health) {
        UUID actor = UUID.randomUUID(), character = UUID.randomUUID(), player = UUID.randomUUID();
        var snapshot = mock(ActorSnapshot.class);
        var physical = mock(PhysicalStateSnapshot.class);
        var hunger = mock(HungerSnapshot.class);
        when(snapshot.actorId()).thenReturn(new ActorId(actor));
        when(physical.actorId()).thenReturn(new ActorId(actor));
        when(physical.pose()).thenReturn(pose);
        when(physical.position()).thenReturn(new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 0, 64, 0, 0, 0));
        when(physical.health()).thenReturn(health);
        when(physical.maximumHealth()).thenReturn(20.0);
        when(physical.capturedTick()).thenReturn(100L);
        when(physical.capturedAt()).thenReturn(Instant.EPOCH);
        when(physical.effects()).thenReturn(List.of());
        when(physical.vehicleEntityId()).thenReturn(Optional.empty());
        when(physical.recentDamage()).thenReturn(Optional.empty());
        when(hunger.actorId()).thenReturn(new ActorId(actor));
        var body = ObservedBodyContext.of(new ActorContext(snapshot, ApiResult.success(physical), ApiResult.success(hunger), ApiResult.failure(ApiOutcome.UNAVAILABLE, "not_captured", "No atomic capture supplied.")),
                ApiResult.failure(ApiOutcome.UNAVAILABLE, "surroundings_not_captured", "Unknown surroundings."),
                new ObservedBodyContext.PlayerNames(Optional.of(player), Map.of()));
        var binding = new ActorMemoryBindings(1).bind(actor, character);
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), player, "InterfaceAccount",
                "Are you all right down there?", List.of(), List.of());
        var resident = new VillagerMindContext(actor, character, "Louisa", "resident", "unknown", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "activity_not_captured");
        return PlayerDialogueGrounding.ground(prompt, resident, body);
    }
}
