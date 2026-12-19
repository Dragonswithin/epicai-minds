package ai.epic.minds.runtime.dialogue;

import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Validates {@code villages.write-names}: whether a model names a village that has no name.
 *
 * <p>The naming is a model request nobody asked for by speaking, which {@link VillageNames}
 * bounds on its own account; this switch lets an operator stop it altogether. It is on by default
 * and matters only where dialogue and a provider are enabled and Villagers keeps village names.
 * Switched off, names already given stay where Villagers keeps them and residents still know
 * them. Parsed once on enable, without world, database or model access; the default and effect
 * are documented at {@code src/main/resources/config.yml}.
 *
 * @param writeNames whether a village without a name has one written the first time a player
 *     talks with one of its residents
 */
public record VillageNameSettings(boolean writeNames) {
    public static VillageNameSettings from(ConfigurationSection config) {
        Objects.requireNonNull(config, "config");
        if (!(config.get("villages.write-names", true) instanceof Boolean flag)) {
            throw new IllegalArgumentException("villages.write-names must be true or false.");
        }
        return new VillageNameSettings(flag);
    }
}
