package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.text.PlayerText;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Gives a village the name somebody typed for it, or takes its name away: the one set of rules
 * behind {@code /minds village} ({@link MindsOperatorCommand}) and the AI tools' {@code name_village}.
 *
 * <p>A typed name is cut to the characters any typed text may keep ({@link PlayerText#filtered}) and
 * then has to pass the judgement a model's name passes ({@link VillageNamePrompt#accepted});
 * {@link #set} takes no other. Villagers keeps the name, through {@link VillageNamePort}, and has
 * stored it once a change is answered as made, so nothing is cached here. {@link VillageNames}, which
 * has a model name the villages that have none, is told of every change. No request is made here: the
 * only one that can follow is that owner's, for another name after {@link #clear}, when somebody next
 * talks with one of the village's residents.
 *
 * <p>Each change leaves one operator line, {@code Village name: outcome=<set|cleared>
 * code=<operator|assistant> village=<key>}, then {@code player=<uuid>} when an operator made it and
 * {@code name=<the name>} when one was set, which is safe to print because it has passed the
 * judgement. Whether the asker may change a name is the caller's to check. Server thread only.
 */
public final class VillageRenaming {
    private final Supplier<Optional<VillageNamePort>> ports;
    private final VillageNames naming;
    private final Consumer<String> log;

    /**
     * @param ports the village owner's naming port, resolved at each use; without one there is no
     *     village to name
     * @param naming the owner that has villages named by a model
     * @param log receives one operator line for each change
     */
    public VillageRenaming(Supplier<Optional<VillageNamePort>> ports, VillageNames naming, Consumer<String> log) {
        this.ports = Objects.requireNonNull(ports, "ports");
        this.naming = Objects.requireNonNull(naming, "naming");
        this.log = Objects.requireNonNull(log, "log");
    }

    /** An owner that finds no village. */
    public static VillageRenaming none() {
        return new VillageRenaming(Optional::empty, VillageNames.none(), line -> { });
    }

    /** The village whose extent holds this spot, or empty when none does or it cannot be said now. */
    public Optional<VillageNamePort.Standing> at(UUID worldId, double x, double y, double z) {
        return port().flatMap(port -> port.villageAt(worldId, x, y, z));
    }

    /** Every village on record by its key, each with its name when it has one; empty when they cannot be said now. */
    public Optional<Map<String, Optional<String>>> names() {
        return port().flatMap(VillageNamePort::names);
    }

    /** The name this village would get for what was typed, or empty when it is no name the village can carry. */
    public Optional<String> accepted(VillageNamePort.Standing village, String typed) {
        return VillageNamePrompt.accepted(PlayerText.filtered(typed), village.namesTaken());
    }

    /**
     * Gives the village a name, in place of the one it may have.
     *
     * @param village as it stands in this tick
     * @param name what {@link #accepted} gave for this village
     * @param operator the player whose command it was; empty for the AI tools
     * @return whether the village's owner took the name
     */
    public boolean set(VillageNamePort.Standing village, String name, Optional<UUID> operator) {
        if (accepted(village, name).filter(name::equals).isEmpty()) {
            throw new IllegalArgumentException("This is no name the village can carry.");
        }
        return change(village, Optional.of(name), Optional.empty(), operator);
    }

    /**
     * Takes the village's name away, so that a model writes another, unlike it.
     *
     * @param village as it stands in this tick
     * @param operator the player whose command it was
     * @return whether the village's owner took the change
     */
    public boolean clear(VillageNamePort.Standing village, UUID operator) {
        return change(village, Optional.empty(), village.name(), Optional.of(operator));
    }

    /** @param discarded the name that a model is not to write for this village again */
    private boolean change(VillageNamePort.Standing village, Optional<String> name, Optional<String> discarded,
                           Optional<UUID> operator) {
        if (!port().map(port -> port.rename(village.villageKey(), name)).orElse(false)) {
            return false;
        }
        naming.forget(village.villageKey(), discarded);
        log.accept("Village name: outcome=" + (name.isPresent() ? "set" : "cleared")
                + " code=" + (operator.isPresent() ? "operator" : "assistant") + " village=" + village.villageKey()
                + operator.map(player -> " player=" + player).orElse("") + name.map(given -> " name=" + given).orElse(""));
        return true;
    }

    private Optional<VillageNamePort> port() {
        return Objects.requireNonNull(ports.get(), "port");
    }
}
