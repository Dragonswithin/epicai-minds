package ai.epic.minds.core;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.state.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Public-contract construction fixture, not native evidence or a historical model payload. */
public final class BodyEvidenceFixture {
    private BodyEvidenceFixture() { }

    public static BodyEvidenceSnapshot capture(ActorId actor, UUID body, UUID world, ActorPose pose, MovementMedium medium) {
        var physical = mock(PhysicalStateSnapshot.class);
        when(physical.actorId()).thenReturn(actor);
        when(physical.position()).thenReturn(new WorldPosition(world, "minecraft:overworld", -754.5, 63, 731.5, 0, 0));
        when(physical.pose()).thenReturn(pose);
        when(physical.medium()).thenReturn(medium);
        when(physical.health()).thenReturn(20.0);
        when(physical.maximumHealth()).thenReturn(20.0);
        when(physical.grounded()).thenReturn(true);
        when(physical.airTicks()).thenReturn(300);
        when(physical.maximumAirTicks()).thenReturn(300);
        when(physical.capturedTick()).thenReturn(2000L);
        when(physical.capturedAt()).thenReturn(Instant.EPOCH);
        var hunger = new HungerSnapshot(actor, 12, 3, 0, true, 2000, Instant.EPOCH);
        var feet = new BodyEvidenceSnapshot.Cell(new BodyEvidenceSnapshot.Position(-755, 63, 731),
                "minecraft:water[level=0]", "minecraft:water", 1.0,
                Set.of(BodyEvidenceSnapshot.Role.FEET, BodyEvidenceSnapshot.Role.BODY));
        var eyes = new BodyEvidenceSnapshot.Cell(new BodyEvidenceSnapshot.Position(-755, 64, 731),
                "minecraft:air", "minecraft:empty", 0, Set.of(BodyEvidenceSnapshot.Role.EYES));
        var support = new BodyEvidenceSnapshot.Cell(new BodyEvidenceSnapshot.Position(-755, 62, 731),
                "minecraft:smooth_sandstone", "minecraft:empty", 0, Set.of(BodyEvidenceSnapshot.Role.BELOW_BODY));
        return new BodyEvidenceSnapshot(actor, body, physical, hunger,
                new BodyEvidenceSnapshot.Bounds(-754.8, 63, 731.2, -754.2, pose == ActorPose.CRAWLING ? 63.6 : 64.8, 731.8),
                false, true, false, false, Optional.of(new BodyEvidenceSnapshot.Contacts(false, true, true)),
                Optional.empty(), Optional.of(new ItemKey("minecraft:bucket")), List.of(feet, eyes, support),
                Optional.empty(), new BodyEvidenceSnapshot.NativeSupport(Optional.of(support.position()), Optional.of(support),
                Optional.empty()), new BodyEvidenceSnapshot.Stillness(2000, 2000, 1));
    }
}
