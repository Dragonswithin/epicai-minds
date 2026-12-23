package ai.epic.minds.tools;

import ai.epic.minds.runtime.dialogue.LastAttempts;
import ai.epic.minds.runtime.dialogue.ReplyCodes;
import ai.epic.minds.runtime.dialogue.ReplyDiagnosis;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Words the {@code explain_reply} answer: the checks of a {@link ReplyDiagnosis}, the one that stands
 * in the way first, and what {@link ReplyCodes} says of how the player's latest tries ended. Pure.
 */
final class ReplyAnswer {
    private ReplyAnswer() {
    }

    /** @param playerName the player's name while they are online; empty otherwise */
    static Map<String, Object> of(UUID playerId, Optional<String> playerName, ReplyDiagnosis.Answer found, Instant now) {
        VillagerMindContext resident = found.resident();
        Optional<ReplyDiagnosis.Check> obstacle = found.obstacle();
        return ToolJson.object(
                "player", ToolJson.object("playerId", playerId.toString(), "name", playerName.orElse(null),
                        "online", playerName.isPresent()),
                "resident", ToolJson.object("characterId", resident.characterId().toString(),
                        "actorId", resident.actorId().toString(), "name", resident.displayName(),
                        "profession", resident.professionLabel(), "villageId", resident.village()),
                "blocked", obstacle.filter(ReplyDiagnosis.Check::certain).isPresent(),
                "conclusion", obstacle.map(ReplyAnswer::conclusion)
                        .orElse("Every rule that can be read is met, so a line typed now should get a reply."),
                "checks", found.checks().stream().map(ReplyAnswer::check).toList(),
                "notKnown", found.unknown(),
                "latestTry", found.tries().map(tries -> attempt(tries.latest(), found.body(), now)).orElse(null),
                "latestTryWithoutReply", found.tries().flatMap(LastAttempts.Tries::unanswered)
                        .map(attempt -> attempt(attempt, found.body(), now)).orElse(null),
                "triesNote", "Tries are remembered since the server started. A click or line is dropped before it counts as "
                        + "a try while the player lacks the permission or dialogue is off.");
    }

    private static String conclusion(ReplyDiagnosis.Check obstacle) {
        return (obstacle.certain() ? "No reply now: " : "Nothing rules a reply out, but one thing stands in its way: ")
                + obstacle.rule() + " saw " + obstacle.seen() + ". Needed: " + obstacle.needs()
                + (obstacle.needs().endsWith(".") ? "" : ".");
    }

    private static Map<String, Object> check(ReplyDiagnosis.Check check) {
        Map<String, Object> row = ToolJson.object("rule", check.rule(), "met", check.met(), "seen", check.seen(),
                "needs", check.needs());
        if (!check.met()) {
            row.put("stops", check.certain() ? "every reply" : "not every reply");
            row.put("code", check.code().orElse(null));
            check.clearsAt().ifPresent(at -> row.put("clearsAt", ToolTimes.utc(at)));
        }
        return row;
    }

    private static Map<String, Object> attempt(LastAttempts.Attempt attempt, Optional<UUID> body, Instant now) {
        ReplyCodes.Meaning meaning = ReplyCodes.of(attempt.code());
        return ToolJson.object(
                "at", ToolTimes.utc(attempt.at()),
                "ageSeconds", ToolTimes.ageSeconds(attempt.at(), now),
                "withThisResident", body.filter(attempt.entityId()::equals).isPresent(),
                "code", attempt.code(),
                "meaning", meaning.meaning(),
                "remedy", meaning.remedy());
    }
}
