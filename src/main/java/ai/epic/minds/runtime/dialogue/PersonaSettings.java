package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * The three persona switches: whether EpicAI-Minds hands residents' natures to Villagers
 * ({@code personas.sync-dispositions}), whether it hands them each resident's friends and pastimes
 * ({@code personas.sync-relations}, {@link ResidentRelationsSync}), and whether it has a model write
 * each character a sheet ({@code personas.write-sheets}).
 *
 * <p>A resident's {@link PersonaTraits} always colour its own speech. The first switch decides
 * only whether they also change behavior another plugin owns, which is why it is off unless an
 * operator turns it on. The second decides whether {@link CharacterSheets} spends one model
 * request on each character a player talks with; it is on by default and matters only where
 * dialogue and a provider are enabled. Parsed once on enable, without world, database or model
 * access; defaults and effects are documented at {@code src/main/resources/config.yml}.
 *
 * @param syncDispositions whether to give Villagers each resident's generosity, sociability and
 *     shrewdness
 * @param writeSheets whether a model writes each character's sheet the first time it is talked with
 * @param syncRelations whether to give Villagers each resident's friends and pastimes
 */
public record PersonaSettings(boolean syncDispositions, boolean writeSheets, boolean syncRelations) {
    /** Settings that write sheets, as the packaged default does. */
    public PersonaSettings(boolean syncDispositions) {
        this(syncDispositions, true);
    }

    /** Settings that hand over no relations, as the packaged default does. */
    public PersonaSettings(boolean syncDispositions, boolean writeSheets) {
        this(syncDispositions, writeSheets, false);
    }

    public static PersonaSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        Object sync = config.get("personas.sync-dispositions", false);
        Object sheets = config.get("personas.write-sheets", true);
        Object relations = config.get("personas.sync-relations", false);
        if (!(sync instanceof Boolean flag) || !(sheets instanceof Boolean written)
                || !(relations instanceof Boolean related)) {
            throw new IllegalArgumentException("personas.sync-dispositions, personas.write-sheets and "
                    + "personas.sync-relations must be true or false.");
        }
        return new PersonaSettings(flag, written, related);
    }
}
