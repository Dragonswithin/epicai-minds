package ai.epic.minds.runtime.dialogue;

/**
 * Hands residents' natures to the owner of resident behavior.
 *
 * <p>A character's {@link PersonaTraits} must show in what it does as well as in what it says, and
 * what residents do among themselves is not EpicAI-Minds' to run. The
 * implementer, {@code VillagerDispositionSync}, gives Villagers each resident's generosity,
 * sociability and shrewdness once; Villagers stores them with the resident and applies them in its
 * own policies, with no call back here. This Minds-owned interface holds no Villagers type, so the plugin can
 * ask for it whether or not Villagers is installed.
 */
public interface ResidentNaturePort {
    /**
     * Gives the behavior owner the nature of residents that do not have one from Minds yet, and
     * what is missing of it to residents given theirs before this plugin handed that part over.
     * Server thread only; bounded work for each call.
     *
     * @return how many residents were given their nature, or the rest of it, by this call
     */
    int sync();
}
