package ai.epic.minds.runtime.dialogue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Test fixture: a {@link VillageNamePort} that keeps the villages' names in a map, where Villagers has
 * its database, for tests of whoever changes a name at somebody's word. It starts with "north", called
 * Stonewatch, where every spot lies, "south", called Dry Creek, and "east", which has no name. The
 * switches make it fail in the ways the real owner can.
 */
public final class RecordedVillages implements VillageNamePort {
    /** Every village by its key with its name. A test may change it behind everybody's back. */
    public final Map<String, Optional<String>> names = new LinkedHashMap<>();
    /** The village that holds every spot. */
    public String here = "north";
    /** Whether the villages cannot be read, as while Villagers is off. */
    public boolean unreadable;
    /** Whether a change is not made and answered so, as when Villagers' database refuses it. */
    public boolean refuses;
    /** Whether a change is not made and yet answered as made, a fault. */
    public boolean forgets;
    /** Runs at the end of every {@link #rename}, whatever it answers. */
    public Runnable afterRename = () -> { };

    public RecordedVillages() {
        names.put("north", Optional.of("Stonewatch"));
        names.put("south", Optional.of("Dry Creek"));
        names.put("east", Optional.empty());
    }

    @Override
    public Optional<Facts> describe(UUID actorId) {
        return Optional.empty();
    }

    @Override
    public Optional<Map<String, Optional<String>>> names() {
        return unreadable ? Optional.empty() : Optional.of(Map.copyOf(names));
    }

    @Override
    public Optional<Standing> villageAt(UUID worldId, double x, double y, double z) {
        return names().map(known -> Standing.among(here, known));
    }

    @Override
    public boolean rename(String villageKey, Optional<String> name) {
        if (!refuses && !forgets) {
            names.put(villageKey, name);
        }
        afterRename.run();
        return !refuses;
    }

    @Override
    public Optional<String> store(String villageKey, String name) {
        return Optional.empty();
    }
}
