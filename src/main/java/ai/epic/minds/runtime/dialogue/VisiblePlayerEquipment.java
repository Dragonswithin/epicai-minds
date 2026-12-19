package ai.epic.minds.runtime.dialogue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Whitelists only the real sight-qualified material-type contract; never copies generic player traits. */
final class VisiblePlayerEquipment {
    private static final List<String> SLOTS = List.of("main_hand", "off_hand", "head", "chest", "legs", "feet");
    private static final Pattern HAND_DISTINCTION = Pattern.compile(
            "\\b(?:(?:which|what|other|free|empty|both|each|either|left|right|main|off|dominant|spare|second|one)\\s*[- ]?hands?"
            + "|hands?\\s+(?:(?:is|are|was|were)\\s+)?(?:which|free|empty|holding|occupied|full)|which of (?:my|your|their|the) hands|offhand|mainhand|dual[- ]?wield)\\b");
    private static final String DEMONSTRATIVE = "(?:this(?: stuff| material)?|these)";
    private static final Pattern PRACTICAL_QUESTION = Pattern.compile(
            "(?:(?:(?:do you )?(?:think|reckon) |(?:do you think|would you say) that )?" + DEMONSTRATIVE
            + " (?:would|will|could|might|can|should) (?:do|work|help|hold|last|suit|make|keep|fix|fill|patch)\\b.*"
            + "|(?:would|will|could|might|can|should) " + DEMONSTRATIVE
            + " (?:do|work|help|hold|last|suit|make|keep|fix|fill|patch)\\b.*"
            + "|(?:can|could|might|should) i use " + DEMONSTRATIVE + "(?: for| to| on| as| here|$).*"
            + "|what (?:could|can) i (?:make|do) with " + DEMONSTRATIVE + ")");
    private static final Pattern COMPETING_SUBJECT = Pattern.compile("[,;:!?]|\\b(?:or|and|instead|rather than|your|yours)\\b");
    private VisiblePlayerEquipment() { }

    /** The caller owns this freshly copied prompt context. Keep captured Core evidence untouched. */
    static void presentForConversation(JsonElement senses, PlayerDialoguePrompt prompt) {
        if (!senses.isJsonObject()) { return; }
        JsonElement seen = senses.getAsJsonObject().get("sees");
        if (seen == null || !seen.isJsonArray()) { return; }
        String input = prompt.input().toLowerCase(Locale.ROOT);
        boolean distinguish = HAND_DISTINCTION.matcher(input).find();
        if (!distinguish && input.contains("other") && !prompt.recentTurns().isEmpty()) {
            PublishedDialogue previous = prompt.recentTurns().getLast();
            distinguish = previous.playerId().equals(prompt.playerId())
                    && HAND_DISTINCTION.matcher(previous.playerText().toLowerCase(Locale.ROOT)).find();
        }
        if (distinguish) { return; }
        for (JsonElement entity : seen.getAsJsonArray()) {
            if (!entity.isJsonObject()) { continue; }
            JsonElement evidence = entity.getAsJsonObject().get("visible_equipment");
            if (evidence == null || !evidence.isJsonObject()) { continue; }
            JsonObject gear = evidence.getAsJsonObject();
            if (!gear.has("main_hand") || !gear.has("off_hand")) { continue; }
            JsonArray held = new JsonArray();
            for (String slot : List.of("main_hand", "off_hand")) {
                String item = gear.remove(slot).getAsString();
                if (!item.equals("empty")) { held.add(item); }
            }
            gear.add("holding", held);
            gear.remove("meaning"); // This turn needs item types. Counts remain explicitly unknown.
        }
    }

    /** A demonstrative in a simple use question can point to the visitor's single visible held type. */
    static Optional<String> likelySubject(JsonElement senses, String input) {
        String question = input.strip().toLowerCase(Locale.ROOT).replaceFirst("[?.!]+$", "").strip();
        if (!PRACTICAL_QUESTION.matcher(question).matches() || COMPETING_SUBJECT.matcher(question).find()
                || !senses.isJsonObject()) { return Optional.empty(); }
        var seen = senses.getAsJsonObject().get("sees");
        if (seen == null || !seen.isJsonArray()) { return Optional.empty(); }
        for (var fact : seen.getAsJsonArray()) {
            if (!fact.isJsonObject()) { continue; }
            var who = fact.getAsJsonObject();
            if (!who.has("the_one_you_are_talking_with") || !who.get("the_one_you_are_talking_with").getAsBoolean()
                    || !who.has("visible_equipment") || !who.get("visible_equipment").isJsonObject()) { continue; }
            var gear = who.getAsJsonObject("visible_equipment");
            if (!gear.has("holding") || !gear.get("holding").isJsonArray()) { continue; }
            var held = gear.getAsJsonArray("holding");
            if (held.isEmpty()) { return Optional.empty(); }
            String first = held.get(0).getAsString();
            for (var item : held) {
                if (!first.equals(item.getAsString())) { return Optional.empty(); }
            }
            return Optional.of(first);
        }
        return Optional.empty();
    }

    static JsonObject of(Map<String, String> traits, Optional<Long> now, long capturedTick, long staleAfterTick) {
        JsonObject result = new JsonObject();
        boolean fresh = now.isPresent() && capturedTick >= 0 && staleAfterTick >= capturedTick
                && capturedTick <= now.orElseThrow() && now.orElseThrow() <= staleAfterTick;
        if (!fresh || !"types_only_counts_unknown".equals(traits.get("visible_equipment"))
                || SLOTS.stream().map(slot -> traits.get("visible_" + slot))
                .anyMatch(key -> key == null || !key.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))) {
            result.addProperty("unknown", "fresh_observer_qualified_gear_not_available");
            return result;
        }
        for (String slot : SLOTS) {
            String key = traits.get("visible_" + slot);
            result.addProperty(slot, key.equals("minecraft:air") ? "empty" : ObservedBodyContext.words(key));
        }
        result.addProperty("stack_counts", "unknown");
        result.addProperty("meaning", "visible hand and worn armor types only; not pocket or hotbar contents");
        return result;
    }
}
