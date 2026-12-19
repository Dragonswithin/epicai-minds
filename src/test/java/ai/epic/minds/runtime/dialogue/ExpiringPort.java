package ai.epic.minds.runtime.dialogue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Simulates Villagers hold renewal, refusal and expiry for conversation tests.
 * The test advances ticks and sets main-thread availability; this port records
 * releases and checks the requested player's identity without contacting Paper.
 */
final class ExpiringPort implements ResidentHoldPort {
    private final AtomicBoolean main;
    private final UUID player;

    ExpiringPort(AtomicBoolean main, UUID player) {
        this.main = main;
        this.player = player;
    }

    final List<UUID> released = new ArrayList<>();
    Result refusal;
    Standing standing = Standing.EFFECTIVE;
    UUID activeHold;
    long expiresTick;
    long ticks;
    int requests;
    int holdsGranted;
    UUID lastActor;

    @Override
    public Result hold(UUID actorId, UUID focusEntityId, int maxTicks) {
        assertTrue(main.get());
        assertEquals(player, focusEntityId);
        requests++;
        lastActor = actorId;
        if (refusal != null) {
            return refusal;
        }
        if (!active()) {
            activeHold = UUID.randomUUID();
            holdsGranted++;
        }
        expiresTick = ticks + maxTicks;
        return Result.held(activeHold, "accepted");
    }

    @Override
    public Standing standing(UUID holdId) {
        assertTrue(main.get());
        return standing;
    }

    @Override
    public boolean release(UUID holdId) {
        assertTrue(main.get());
        released.add(holdId);
        if (holdId.equals(activeHold)) {
            activeHold = null;
        }
        return true;
    }

    boolean active() {
        return activeHold != null && ticks < expiresTick;
    }

    void requireHoldUnbroken() {
        if (activeHold != null) {
            assertTrue(active(), "the hold lapsed while its conversation was open");
        }
    }
}
