package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds the one request that asks a model to write a character's {@link PersonaSheet}, and
 * judges whether what came back may be kept.
 *
 * <p>The request tells the model what a villager of this world is (the same primer every
 * resident's role text carries) and gives it the facts Villagers holds about the character (name,
 * trade, gender, daily rhythm, the neighbours it knows) and its {@link PersonaTraits}. The sheet
 * must add colour to those without contradicting them, be written to the villager in the second
 * person so it can stand in the role text as it is, name nobody but those neighbours, and say
 * nothing of players or events, which are for memory to hold. The context carries no player and no
 * identifier.
 *
 * <p>The provider's codec has already made sure the reply is a well-formed sheet within its
 * bounds, shortening an over-long part at a word ({@code PersonaSheet.fromReply}) and naming the
 * part and check of any other refusal in its reason. {@link #accepted} adds the one judgment that needs this package: a sheet any part of
 * which speaks as software, by {@link ReplyGuard}, is refused, since every part of a kept sheet is
 * shown to the character's model on every turn. Pure: no state, no I/O.
 */
public final class PersonaSheetPrompt {
    /** Visible-output budget asked for a sheet, in tokens. */
    static final int OUTPUT_TOKENS = 1_024;
    private static final String TASK = """
            You write the character sheet of one villager in a Minecraft world. Later that villager will \
            talk with players, and the sheet is what keeps them one person from day to day. It must fit \
            every fact and every part of the nature given in "context", and add colour to them without \
            contradicting any.
            """;
    private static final String RULES = """
            How to write it:
            - Write to the villager: every sentence addresses them as "you" ("You talk slowly...", "You fear...").
            - This is an ordinary person of a village: no royalty, prophecy, magic, secret errands or great \
            deeds, and nothing from any world but this one.
            - Fit the trade, the daily rhythm and the nature. Someone tight-fisted does not wish to give \
            things away; someone solitary does not love a crowd.
            - Name nobody except the neighbours listed in context, and say nothing about players, visitors \
            or any particular event. Those are for the villager to learn in time.
            - Likes and dislikes are plain things of village life: a food, a kind of weather, an animal, a \
            chore, a sound, a habit.
            - Plain words. No lists inside a sentence and no markup.
            """;

    private PersonaSheetPrompt() {
    }

    /** The request that writes this resident's sheet, charged to its actor. */
    public static LanguageModelRequest request(VillagerMindContext resident) {
        Objects.requireNonNull(resident, "resident");
        PersonaTraits traits = PersonaTraits.of(resident.characterId());
        JsonObject context = new JsonObject();
        context.addProperty("name", resident.displayName());
        context.addProperty("trade", resident.professionLabel());
        context.addProperty("gender", resident.gender().toLowerCase(Locale.ROOT));
        String rhythm = ResidentRolePrompt.rhythm(resident.schedule());
        if (!rhythm.isEmpty()) {
            context.addProperty("daily_rhythm", rhythm);
        }
        context.addProperty("nature", traits.nature());
        if (!resident.neighbours().isEmpty()) {
            JsonArray neighbours = new JsonArray();
            resident.neighbours().forEach(neighbour ->
                    neighbours.add(neighbour.name() + " (" + neighbour.professionLabel() + ")"));
            context.add("neighbours", neighbours);
        }
        return new LanguageModelRequest(resident.actorId(), UUID.randomUUID(), LanguageModelRequest.Intent.PERSONA,
                TASK + "\n" + ResidentRolePrompt.WORLD + "\n" + RULES, context.toString(),
                "Write the character sheet of " + resident.displayName() + ".", OUTPUT_TOKENS);
    }

    /**
     * Reads a completed request's text as a sheet that may be kept.
     *
     * @return the sheet, or empty when the text is not one or a part of it speaks as software
     */
    public static Optional<PersonaSheet> accepted(String sheetJson) {
        PersonaSheet sheet;
        try {
            sheet = PersonaSheet.fromJson(sheetJson);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        String whole = String.join(" ", sheet.speech(), String.join(" ", sheet.likes()),
                String.join(" ", sheet.dislikes()), sheet.fear(), sheet.wish(), sheet.work(), sheet.neighbours(),
                sheet.past());
        return ReplyGuard.violation(whole, "").isPresent() ? Optional.empty() : Optional.of(sheet);
    }
}
