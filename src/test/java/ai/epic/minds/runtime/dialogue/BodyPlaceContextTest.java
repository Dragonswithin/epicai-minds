package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.state.*;
import ai.epic.minds.core.ActorContext;
import ai.epic.minds.core.BodyEvidenceFixture;
import ai.epic.minds.memory.ActorMemoryBindings;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Constructed counterparts of the reported own-water and own-crawling cases; no historical payload claim. */
final class BodyPlaceContextTest {
    private final ActorId actor = ActorId.random();
    private final UUID bodyId = UUID.randomUUID(), world = UUID.randomUUID(), character = UUID.randomUUID();

    @Test
    void actualWaterCellsAndOwnHeldTypeSurviveTheBuiltRequestWithoutCoordinatesOrIdentityIds() {
        var body = BodyEvidenceFixture.capture(actor, bodyId, world, ActorPose.STANDING, MovementMedium.SHALLOW_WATER);
        var request = grounded(body);
        var senses = JsonParser.parseString(request.context()).getAsJsonObject().getAsJsonObject("you_sense");
        assertEquals("shallow water", senses.getAsJsonObject("condition").get("movement_medium").getAsString());
        assertFalse(senses.getAsJsonObject("condition").get("eyes_underwater").getAsBoolean());
        var place = senses.getAsJsonObject("body_place");
        assertTrue(place.getAsJsonArray("cells").toString().contains("water[level=0]"));
        assertTrue(place.getAsJsonArray("cells").toString().contains("eyes"));
        assertEquals("smooth sandstone", place.getAsJsonObject("stored_native_support").get("block_state").getAsString());
        assertEquals("bucket", place.getAsJsonObject("actual_held_item_types").get("off_hand").getAsString());
        assertEquals("empty", place.getAsJsonObject("actual_held_item_types").get("main_hand").getAsString());
        assertTrue(place.getAsJsonObject("observed_stillness").has("duration"));
        assertEquals("unknown", place.get("stuck_state").getAsString());
        String wire = request.instruction() + request.context() + request.setting() + request.input();
        for (String internal : List.of(actor.value().toString(), bodyId.toString(), world.toString(), character.toString(),
                "-754", "731.5", "captured_tick", "2000", "InterfaceAccount")) {
            assertFalse(wire.contains(internal), internal);
        }
    }

    @Test
    void crawlAndObservedPotCellAreOwnBodyEvidenceButNeverAProofOfTrapOrClearExit() {
        var original = BodyEvidenceFixture.capture(actor, bodyId, world, ActorPose.CRAWLING, MovementMedium.AIR);
        var pot = new BodyEvidenceSnapshot.Cell(new BodyEvidenceSnapshot.Position(-755, 62, 731),
                "minecraft:flower_pot", "minecraft:empty", 0, Set.of(BodyEvidenceSnapshot.Role.BELOW_BODY));
        var body = copy(original, List.of(pot), Optional.empty(), new BodyEvidenceSnapshot.Stillness(1980, 2000, 21));
        var request = grounded(body);
        var senses = JsonParser.parseString(request.context()).getAsJsonObject().getAsJsonObject("you_sense");
        assertEquals("you, the resident speaking", senses.get("body_subject").getAsString());
        assertEquals("crawling", senses.getAsJsonObject("condition").get("pose").getAsString());
        var place = senses.getAsJsonObject("body_place");
        assertTrue(place.getAsJsonArray("cells").toString().contains("flower pot"));
        assertEquals(1, place.getAsJsonObject("observed_stillness").get("observed_seconds").getAsDouble());
        assertEquals("unknown", place.get("held_duration").getAsString());
        assertEquals("unknown", place.get("stuck_state").getAsString());
        assertTrue(request.instruction().contains("not a duration of being trapped"));
        assertTrue(request.instruction().contains("do not certify a clear route"));
    }

    @Test
    void unavailableGeometryEquipmentAndResetStillnessNeverBecomeDryEmptyOrLongHeld() {
        var original = BodyEvidenceFixture.capture(actor, bodyId, world, ActorPose.CRAWLING, MovementMedium.OTHER);
        var body = new BodyEvidenceSnapshot(actor, bodyId, original.physical(), original.hunger(), original.bounds(),
                true, false, true, true, Optional.empty(), Optional.empty(), Optional.empty(), List.of(),
                Optional.of("geometry_not_loaded"), new BodyEvidenceSnapshot.NativeSupport(Optional.empty(),
                Optional.empty(), Optional.of("support_not_loaded")), new BodyEvidenceSnapshot.Stillness(2000, 2000, 1));
        var place = BodyPlaceContext.of(ApiResult.success(body));
        assertTrue(place.getAsJsonObject("cells").has("unknown"));
        assertTrue(place.getAsJsonObject("native_contacts").has("unknown"));
        assertTrue(place.getAsJsonObject("actual_held_item_types").has("unknown"));
        assertTrue(place.getAsJsonObject("stored_native_support").has("unknown"));
        assertFalse(place.getAsJsonObject("observed_stillness").has("observed_seconds"));
        assertEquals("unknown", place.get("held_duration").getAsString());
        assertTrue(BodyPlaceContext.of(ApiResult.failure(ApiOutcome.UNAVAILABLE, "unknown", "Unavailable")).has("unknown"));
    }

    private ai.epic.minds.llm.LanguageModelRequest grounded(BodyEvidenceSnapshot body) {
        var snapshot = mock(ActorSnapshot.class);
        when(snapshot.actorId()).thenReturn(actor);
        when(snapshot.bindingAvailable()).thenReturn(true);
        when(snapshot.providerKey()).thenReturn(ActorProviderKey.paperMannequin(bodyId));
        var core = new ActorContext(snapshot, ApiResult.success(body.physical()), ApiResult.success(body.hunger()),
                ApiResult.success(body));
        var observed = ObservedBodyContext.of(core, ApiResult.failure(ApiOutcome.UNAVAILABLE, "unknown", "Not captured."));
        var binding = new ActorMemoryBindings(1).bind(actor.value(), character);
        var prompt = PlayerDialogueGrounding.dialogue(binding, UUID.randomUUID(), UUID.randomUUID(), "InterfaceAccount",
                "Are you all right down there?", List.of(), List.of());
        var resident = new VillagerMindContext(actor.value(), character, "Louisa", "carpenter", "female", "home", "STANDARD",
                Optional.empty(), ApiOutcome.UNAVAILABLE, "unknown");
        return PlayerDialogueGrounding.ground(prompt, resident, observed);
    }

    private static BodyEvidenceSnapshot copy(BodyEvidenceSnapshot body, List<BodyEvidenceSnapshot.Cell> cells,
            Optional<String> unknown, BodyEvidenceSnapshot.Stillness span) {
        return new BodyEvidenceSnapshot(body.actorId(), body.bodyId(), body.physical(), body.hunger(), body.bounds(),
                body.coreHeld(), body.equipmentAvailable(), body.nativeImmovable(), body.fixedNativePose(), body.contacts(),
                body.mainHand(), body.offHand(), cells, unknown, body.nativeSupport(), span);
    }
}
