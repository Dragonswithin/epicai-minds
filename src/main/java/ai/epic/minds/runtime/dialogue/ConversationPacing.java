package ai.epic.minds.runtime.dialogue;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Recognizes a visitor finishing a topic in their own delivered conversation, including a clear
 * answer to a repeated factual question. An explicitly named direction stays answered through one
 * directly answered follow-up from the same visitor and resident.
 * {@link PlayerDialogueGrounding} uses that history to guide the model. {@link DialogueTurns} can end
 * an ordinary direct reply with its existing acknowledgment if the visitor has run out of details,
 * or keep a different question or farewell the resident already supplied.
 * This pure English text policy neither requests a generation nor reads players, actions or world state.
 */
final class ConversationPacing {
    private static final String FAREWELL = "Take care.";
    private static final Pattern QUESTION_SENTENCE = Pattern.compile("[^.!?]*\\?[!?]*");
    // A completed act the visitor reports firsthand can come straight back as "Mended it, have you?"
    // Keep questions about how, where, who or a different object; those can still move the conversation on.
    private static final Pattern REPORTED_ACT = Pattern.compile(
            "i (?:(?:have|just|finally|already) )*(?<verb>[a-z]+ed|built|found|made|sewn|won|caught) [a-z0-9' -]+[.!]?");
    private static final Pattern ECHOED_ACT = Pattern.compile(
            "(?i)^([a-z]+)(?: it)?, (?:have you|did you|is it)\\?\\s+(?=[A-Za-z])");
    private static final Pattern ECHOED_PHRASE = Pattern.compile(
            "(?i)^(?:(?:a|an|the) )?([a-z]+(?: [a-z]+){1,5}), (?:is it|you say)\\?\\s+(?=[A-Za-z])");
    private static final Pattern COUNTED = Pattern.compile("\\b(?:" + StatedPrices.NUMBER + ")\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUALIFIED = Pattern.compile(
            "\\b(?:not|never|no|nothing|nobody|maybe|perhaps|if|but|or|and|unless|tried|almost|nearly)\\b|n't");
    private static final Pattern GREETING = Pattern.compile(
            "(?:(?:hi|hello|hey)(?: there)?|good (?:morning|afternoon|evening)|"
            + "(?:(?:it is|it's) )?(?:good|nice|lovely) to (?:see (?:you(?: again)?|a familiar face)|meet you)|"
            + "how (?:are you|have you been)|how's (?:it going|your day)|long day|"
            + "(?:this is|it's) my first (?:time|visit) (?:here|in (?:this|your) village)|"
            + "i(?:'m| am) (?:new here|just visiting)|i(?:'ve| have) never been here before)[.!?]*");
    private static final Pattern OCCUPATION = Pattern.compile(
            "(?:what(?: is|'s) your (?:job|occupation|profession)|what (?:kind of )?work do you do(?: here)?"
            + "|(?:do you|are you (?:the one|the person) who) (?:owns?|runs?|operates?) (?:a|this|the) (?:shop|store|bakery|farm)(?: here)?"
            + "|is (?:this|that) your (?:shop|store|bakery|farm)|are you (?:a|the) (?:shopkeeper|farmer|baker|librarian|pirate))"
            + "[?!.]*");
    private static final String SUBJECT = "(?:the [a-z]+|they|he|she|it|you|i|we)";
    private static final Pattern DIRECTION_QUESTION = Pattern.compile("(?:which way|(?:what|which) direction) "
            + "(?<movement>(?:was|were|is|are|did) (?<subject>" + SUBJECT
            + ") (?:heading|headed|going|go|head|walking|walk|running|run|moving|move))");
    private static final Pattern DIRECTION_ANSWER = Pattern.compile("(?:(" + SUBJECT + ") "
            + "(?:(?:was|were|is|are) )?(?:heading|headed|going|went|walking|walked|running|ran|moving|moved) )?"
            + "(?:due |to the )?(?:north(?:[ -]?(?:east|west))?|south(?:[ -]?(?:east|west))?|east|west)"
            + "(?:,? towards? (?:the )?[a-z]+)?");
    private static final Pattern FACTUAL_YES_NO = Pattern.compile("(?:did|do|does|was|were|are|is|has|have) "
            + "(?:the [a-z]+|they|he|she|it) .+");
    private static final Pattern DEFINITE_ANSWER = Pattern.compile(
            "(?:yes|yeah|yep)(?:,? (?:all|both|every one) of them)?|(?:no|nope)(?:,? (?:none|neither) of them)?");
    private static final Pattern FINISHED = Pattern.compile(
            "(?:(?:that(?:'s| is)|that's about) all (?:i (?:know|saw|heard|remember)|there is)(?: about (?:that|it))?"
            + "|(?:i have |i've got |i got |there(?:'s| is) )?(?:nothing|no more)(?: else| more)?"
            + " (?:to (?:add|tell(?: you)?|say)|(?:details?|information)(?: to (?:add|share))?)"
            + "|(?:i )?(?:wouldn't|would not|don't|do not) know (?:what to look for|any(?:thing)? (?:more|else))"
            + "|(?:i )?(?:didn't|did not|couldn't|could not) (?:notice|see|hear|tell) (?:anything (?:more|else)|any more))");
    private static final Pattern OBSERVATION = Pattern.compile(
            "(?:i )?(?:didn't|did not|couldn't|could not|don't|do not) (?:notice|see|hear|remember|tell) (.+)");
    private static final Pattern ESTIMATE = Pattern.compile("(?:i (?:don't|do not) think|i doubt) (?:they|it|he|she) (.+)");
    private static final Pattern CLAUSES = Pattern.compile("[.!;,]+|\\s+(?:but|and|though|however)\\s+");
    private static final Pattern WORDS = Pattern.compile("[^a-z]+");
    private static final Pattern REFERS_BACK = Pattern.compile("\\b(?:them|their|they|those)\\b");
    private static final Set<String> QUESTION_WORDS = Set.of("you", "your", "see", "seen", "know", "think",
            "where", "which", "when", "why", "there", "with", "else", "could", "would", "have", "about",
            "some", "anything", "something", "were", "for", "are", "and", "from", "what", "like");
    private static final Set<String> GRAMMAR = Set.of("the", "their", "its", "his", "her", "a", "an",
            "how", "what", "any", "about", "of", "to", "it", "had", "was", "were", "did", "went",
            "made", "got", "very", "much", "that", "at", "all");

    private ConversationPacing() { }

    /** Match the whole line so a greeting followed by a request still gets the full action references. */
    static boolean socialOpening(String input) {
        String words = input.strip().toLowerCase(Locale.ROOT).replace('’', '\'');
        return GREETING.matcher(words).matches() || OCCUPATION.matcher(words).matches();
    }

    /** The last two delivered resident replies must both have asked this speaking player a question. */
    static boolean successiveQuestions(List<PublishedDialogue> history, UUID playerId) {
        if (history.size() < 2) {
            return false;
        }
        for (PublishedDialogue turn : history.subList(history.size() - 2, history.size())) {
            if (!turn.playerId().equals(playerId) || !turn.playerSpoke() || !turn.residentText().stripTrailing().endsWith("?")) {
                return false;
            }
        }
        return true;
    }

    /** Keeps the resident's other words in order when removing a repeated question or closing a finished account. */
    static String finishAccount(List<PublishedDialogue> history, UUID playerId, String input, String reply) {
        if (!reply.contains("?") || input.contains("?")) {
            return reply;
        }
        reply = afterEcho(input, reply);
        if (history.isEmpty() || !reply.contains("?")) { return reply; }
        boolean finished = successiveQuestions(history, playerId) && finishedAnswer(input, history.getLast().residentText());
        String answered = answeredQuestion(history.getLast(), playerId, input);
        if (!finished && answered.isEmpty()) {
            return reply;
        }
        String earlier = answered.isEmpty() ? "" : namedPastQuestionBeforeFollowUp(history, playerId);
        var questions = QUESTION_SENTENCE.matcher(reply);
        var kept = new StringBuilder();
        int removedThrough = 0;
        while (questions.find()) {
            String question = questionText(questions.group());
            if ((!question.isEmpty() && (question.equals(answered) || question.equals(earlier)))
                    || (finished && asksAboutTheirAccount(questions.group(), input, history))) {
                kept.append(reply, removedThrough, questions.start());
                removedThrough = questions.end();
            }
        }
        if (removedThrough == 0) {
            return reply;
        }
        String tail = reply.substring(removedThrough);
        String remaining = kept.append(tail).toString().strip();
        if ((!finished && !remaining.isEmpty()) || remaining.contains("?") || !tail.isBlank()) {
            return remaining;
        }
        if (remaining.isEmpty() || remaining.length() + FAREWELL.length() + 1 > PublishedDialogue.MAX_RESIDENT_TEXT_CHARACTERS) {
            return "Thanks for letting me know. " + FAREWELL;
        }
        return remaining + " " + FAREWELL;
    }

    private static String afterEcho(String input, String reply) {
        String report = input.strip().toLowerCase(Locale.ROOT).replaceFirst("[.!]$", "");
        if (QUALIFIED.matcher(report).find()) { return reply; }
        var echo = ECHOED_ACT.matcher(reply);
        var act = REPORTED_ACT.matcher(report);
        if (echo.find() && act.matches() && act.group("verb").equalsIgnoreCase(echo.group(1))) {
            return reply.substring(echo.end());
        }
        var phrase = ECHOED_PHRASE.matcher(reply);
        if (phrase.find() && act.matches() && !COUNTED.matcher(phrase.group(1)).find()
                && report.endsWith(" " + phrase.group(1).toLowerCase(Locale.ROOT))) {
            return reply.substring(phrase.end());
        }
        return reply;
    }

    /** A single recent question with a definite answer. Other speakers, compound questions, uncertainties
     * and new details leave the resident free to ask again. No generated interpretation is used here. */
    private static String answeredQuestion(PublishedDialogue previous, UUID playerId, String input) {
        if (!previous.playerSpoke() || !previous.playerId().equals(playerId)) { return ""; }
        var questions = QUESTION_SENTENCE.matcher(previous.residentText());
        if (!questions.find()) { return ""; }
        String asked = questionText(questions.group());
        if (questions.find() || asked.contains(" or ") || asked.contains(" and ")) { return ""; }
        String answer = input.strip().toLowerCase(Locale.ROOT).replaceFirst("[.!]+$", "").strip();
        if (DEFINITE_ANSWER.matcher(answer).matches() && FACTUAL_YES_NO.matcher(asked).matches()) { return asked; }
        var question = DIRECTION_QUESTION.matcher(asked);
        var direction = DIRECTION_ANSWER.matcher(answer);
        if (!question.matches() || !direction.matches()) { return ""; }
        String subject = question.group("subject"), speakerSubject = direction.group(1);
        if (speakerSubject == null) { return asked; }
        if (subject.equals("you")) { return speakerSubject.equals("i") ? asked : ""; }
        if (subject.equals("i")) { return speakerSubject.equals("you") ? asked : ""; }
        if (speakerSubject.equals(subject)
                || (subject.startsWith("the ") && Set.of("he", "she", "it", "they").contains(speakerSubject))) { return asked; }
        return "";
    }

    /** A named subject stays identifiable after one answered follow-up. Pronouns belong to their original turn. */
    private static String namedPastQuestionBeforeFollowUp(List<PublishedDialogue> history, UUID playerId) {
        if (history.size() < 2) { return ""; }
        PublishedDialogue followUp = history.getLast();
        PublishedDialogue previous = history.get(history.size() - 2);
        if (!previous.actorId().equals(followUp.actorId()) || !previous.characterId().equals(followUp.characterId())) {
            return "";
        }
        String answered = answeredQuestion(previous, playerId, followUp.playerLine());
        var direction = DIRECTION_QUESTION.matcher(answered);
        boolean namedDirection = direction.matches() && direction.group("subject").startsWith("the ");
        boolean namedPastFact = answered.matches("(?:did|was|were) the [a-z]+ .+");
        return namedDirection || namedPastFact ? answered : "";
    }

    private static String questionText(String sentence) {
        String text = sentence.strip().toLowerCase(Locale.ROOT).replaceFirst("[?!]+$", "").strip();
        var direction = DIRECTION_QUESTION.matcher(text);
        // "Which way" and "what direction" ask the same thing when the subject, tense and movement agree.
        return direction.matches() ? "which way " + direction.group("movement") : text;
    }

    private static boolean asksAboutTheirAccount(String question, String input, List<PublishedDialogue> history) {
        String words = question.toLowerCase(Locale.ROOT);
        if (REFERS_BACK.matcher(words).find()) {
            return true;
        }
        String recent = input + " " + history.getLast().playerText() + " " + history.get(history.size() - 2).playerText();
        var answers = List.of(WORDS.split(recent.toLowerCase(Locale.ROOT)));
        for (String word : WORDS.split(words)) {
            if (word.length() > 2 && !GRAMMAR.contains(word) && !QUESTION_WORDS.contains(word) && answers.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean finishedAnswer(String input, String lastReply) {
        var lastWords = List.of(WORDS.split(lastReply.toLowerCase(Locale.ROOT)));
        boolean declined = false;
        for (String part : CLAUSES.split(input.toLowerCase(Locale.ROOT).replace('’', '\''))) {
            String clause = part.strip();
            if (clause.isEmpty()) {
                continue;
            }
            if (FINISHED.matcher(clause).matches()) {
                declined = true;
                continue;
            }
            var observation = OBSERVATION.matcher(clause);
            if (observation.matches() && refersToKnownDetail(observation.group(1), lastWords)) {
                continue;
            }
            var estimate = ESTIMATE.matcher(clause);
            if (!estimate.matches() || !refersToKnownDetail(estimate.group(1), lastWords)) {
                return false; // A new statement, request or topic keeps the player's turn open.
            }
        }
        return declined;
    }

    private static boolean refersToKnownDetail(String detail, List<String> lastWords) {
        boolean referred = false;
        for (String word : WORDS.split(detail)) {
            if (word.isEmpty() || GRAMMAR.contains(word)) {
                continue;
            }
            if (!lastWords.contains(word)) {
                return false;
            }
            referred = true;
        }
        return referred;
    }
}
