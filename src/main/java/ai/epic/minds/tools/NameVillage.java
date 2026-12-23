package ai.epic.minds.tools;

import ai.epic.minds.runtime.dialogue.VillageNamePort;
import ai.epic.minds.runtime.dialogue.VillageNamePrompt;
import ai.epic.minds.runtime.dialogue.VillageRenaming;
import ai.epic.minds.tools.ToolCatalog.Change;
import java.util.Map;
import java.util.Optional;

/**
 * Plans {@code name_village}, the one change an AI assistant may make here: a village gets a name, in
 * place of the one it may have.
 *
 * <p>{@link VillageRenaming}, the owner behind {@code /minds village name}, says which villages there
 * are, judges the name and gives it, so the command and this operation keep the same rules. An
 * assistant stands nowhere, so it gives the village's key instead. {@link #plan} looks and changes
 * nothing; {@link ToolPlans} asks it for the plan, and again in the tick in which the change is made.
 * It refuses an unknown village, a name the command refuses, and a name the village has already.
 *
 * <p>The state before and after is the village's key and name, and the one after is read back from
 * Villagers, which has stored the name by then. Naming asks no model. Taking a name away has no
 * operation, because a model is then asked to write another. Server thread only.
 */
final class NameVillage {
    private NameVillage() {
    }

    /**
     * Decides one naming.
     *
     * @param villageId the village's key
     * @param typed the wished name as the caller gave it
     * @throws ToolFailure when Villagers cannot be asked now, there is no such village, or a rule forbids the name
     */
    static Change plan(VillageRenaming villages, String villageId, String typed) throws ToolFailure {
        Map<String, Optional<String>> names = villages.names().orElseThrow(() -> new ToolFailure(ToolFailure.Code.NOT_READY,
                "EpicAI-Villagers keeps the villages' names and cannot tell them now, so nothing was changed. status shows "
                        + "whether it answers."));
        if (!names.containsKey(villageId)) {
            throw new ToolFailure(ToolFailure.Code.NOT_FOUND, "No village has this ID now; residents gives the villageId of "
                    + "every resident's village. A village's ID can change when its beds change.");
        }
        VillageNamePort.Standing village = VillageNamePort.Standing.among(villageId, names);
        String name = villages.accepted(village, typed).orElseThrow(() -> new ToolFailure(ToolFailure.Code.REFUSED,
                "That is not a name a village can carry: " + VillageNamePrompt.RULE + ". A bare word for a settlement, such as "
                        + "Village, is none either, nor is one of fewer than three letters. residents shows the names other "
                        + "villages have."));
        if (village.name().filter(name::equals).isPresent()) {
            throw new ToolFailure(ToolFailure.Code.REFUSED, "The village is called " + name + " already.");
        }
        return new Change(effect(village, name, typed), state(villageId, village.name()), undo(village.name()),
                () -> give(villages, village, name));
    }

    private static String effect(VillageNamePort.Standing village, String name, String typed) {
        return "The village " + village.name().map(former -> former + " (" + village.villageKey() + ")")
                .orElse(village.villageKey() + ", which has no name yet,") + " will be called " + name + ". Its residents use "
                + "the name from their next answer on." + (name.equals(typed.strip()) ? "" : " This is what is left of the given "
                + "name: a village's name keeps plain ASCII characters only.");
    }

    private static String undo(Optional<String> former) {
        return former.map(name -> "Call name_village for the same village with the name " + name + ".")
                .orElse("An operator who stands in the village takes the name away with /minds village rename. Unless "
                        + "villages.write-names is false, a model then writes one when somebody next talks with a resident "
                        + "there, which costs one request.");
    }

    /** Gives the name and reads it back; a name that Villagers did not take, and that left the old one standing, is a refusal. */
    private static Map<String, Object> give(VillageRenaming villages, VillageNamePort.Standing village, String name)
            throws ToolFailure {
        boolean taken = villages.set(village, name, Optional.empty());
        Optional<String> now = villages.names().map(names -> names.get(village.villageKey()))
                .orElseThrow(() -> new IllegalStateException("The village's name cannot be read back"));
        if (!taken && now.equals(village.name())) {
            throw new ToolFailure(ToolFailure.Code.NOT_READY, "EpicAI-Villagers did not take the name, so nothing was changed. "
                    + "The server log says so when its database refused it. Try again later.");
        }
        if (now.filter(name::equals).isEmpty()) {
            throw new IllegalStateException("The village has another name than the one given to it");
        }
        return state(village.villageKey(), now);
    }

    private static Map<String, Object> state(String villageId, Optional<String> name) {
        return ToolJson.object("villageId", villageId, "villageName", name.orElse(null));
    }
}
