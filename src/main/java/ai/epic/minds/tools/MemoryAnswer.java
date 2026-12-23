package ai.epic.minds.tools;

import ai.epic.minds.memory.CharacterMemorySummary;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Words the {@code resident_memory} answer: a {@link CharacterMemorySummary} with the page that was
 * asked for.
 *
 * <p>The summary holds the text of what was said in a talk only with full access. Without it, an
 * entry of one says here that its text is withheld, so that nobody takes the gap for an empty
 * memory. Pure.
 */
final class MemoryAnswer {
    private MemoryAnswer() {
    }

    /** @param offset how many entries the page skipped */
    static Map<String, Object> of(CharacterMemorySummary summary, int offset) {
        Map<String, Object> answer = ToolJson.object(
                "characterId", summary.characterId().toString(),
                "total", summary.total(),
                "byKind", ToolJson.object(
                        "talk", summary.kinds().getOrDefault(CharacterMemorySummary.Kind.TALK, 0),
                        "deed", summary.kinds().getOrDefault(CharacterMemorySummary.Kind.DEED, 0),
                        "life", summary.kinds().getOrDefault(CharacterMemorySummary.Kind.LIFE, 0)),
                "oldestAt", ToolTimes.utc(summary.oldest()),
                "newestAt", ToolTimes.utc(summary.newest()),
                "toldInConfidence", summary.confidences(),
                "playersMet", summary.playersMet(),
                "deals", summary.deals(),
                "topics", summary.topics().stream().map(topic -> ToolJson.object("topic", topic.topic().orElse(null),
                        "entries", topic.entries(), "newestAt", ToolTimes.utc(topic.newest()))).toList(),
                "counterparts", summary.counterparts(),
                "counterpartsMostOften", summary.mostOften().stream().map(somebody -> ToolJson.object(
                        "id", somebody.id().toString(), "is", word(somebody.who()), "entries", somebody.entries(),
                        "newestAt", ToolTimes.utc(somebody.newest()))).toList(),
                "entries", summary.page().stream().map(MemoryAnswer::entry).toList());
        int next = offset + summary.page().size();
        if (!summary.page().isEmpty() && next < summary.total()) {
            answer.put("nextOffset", next);
        }
        if (summary.total() == 0) {
            answer.put("note", "Nothing is stored under this ID. Either the resident has nothing to remember yet, or the ID "
                    + "is no character's; the residents operation lists those of today.");
        }
        return answer;
    }

    private static Map<String, Object> entry(CharacterMemorySummary.Entry entry) {
        Map<String, Object> row = ToolJson.object(
                "kind", word(entry.kind()),
                "topic", entry.topic().orElse(null),
                "lasting", entry.lasting(),
                "with", entry.with().map(UUID::toString).orElse(null),
                "toldInConfidence", entry.confidential(),
                "happenedAt", ToolTimes.utc(entry.happenedAt()));
        if (entry.text().isPresent()) {
            row.put("text", entry.text().orElseThrow());
        } else {
            row.put("textWithheld", true);
        }
        return row;
    }

    private static String word(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
