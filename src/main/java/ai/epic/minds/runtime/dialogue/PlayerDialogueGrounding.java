package ai.epic.minds.runtime.dialogue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.minds.llm.LanguageModelRequest;
import ai.epic.minds.memory.ActorMemoryBindings.Binding;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.PersonaSheet;
import ai.epic.minds.runtime.villagers.VillagerMindContext;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Builds a resident's dialogue request from whole sources.
 *
 * <p>This pure owner reads no live actor, provider, model, or database. The caller supplies a
 * validated {@link PlayerDialoguePrompt}, the runtime's freshly captured resident profile and the
 * body's {@link ObservedBodyContext} block. The request it returns has four parts. The system text
 * is {@link ResidentRolePrompt}: who the resident is and how it speaks. The history is the
 * conversation's delivered turns as real conversation messages, the player's as
 * {@code {"input": ...}} and the resident's as {@code {"text": ...}}, the same shapes the current
 * turn and the reply use. When several players are talking with the resident, a turn another of
 * them spoke carries {@code said_by}, and the answer it got {@code said_to}, with the name that
 * player gave the character or the words for one who gave none. The setting is the part of the
 * context read from the resident and its village alone, never from the player: what Villagers
 * reports of its day, what it knows of its own village's places when the prompt carries
 * {@link VillageKnowledge}'s entry, and what it wants, under a key that says to mention it only
 * when asked. Being the same for every player of a gathering and, while the resident stands held,
 * for every turn, it may be sent once ahead of the history for Claude's prompt cache
 * ({@link LanguageModelRequest#setting}); otherwise it heads the context. The context is one
 * single-level JSON object for this turn only: who the resident is speaking with, what its body
 * senses, what it can do for the player this turn when the prompt carries an {@link ActionMenu}
 * (the request then asks for a reply that may propose an action), and what it remembers under a
 * key that says to mention it only when it comes up.
 *
 * <p>Nothing internal reaches the model: no UUID, tick, coordinate or outcome code. A section a
 * read could not supply is the word {@code unknown}. Mandatory role text, senses and current input
 * must fit first. Up to {@value #MAX_RECENT_TURNS} newest delivered turns are then admitted newest
 * first, stopping at the first whole turn that does not fit, and stay in chronological order.
 * Finally up to {@value #MAX_MEMORY_ENTRIES} newest memories are admitted in repository order,
 * and beside them up to {@value #MAX_DEED_ENTRIES} of what this very player did,
 * stopping at the first that does not fit or at {@value #MAX_MEMORY_CHARACTERS} summary characters,
 * and after them the prompt's hearsay under its own bound of {@value #MAX_HEARSAY_CHARACTERS}.
 * Sources are never truncated, and omitted entries remain in their owning session or repository.
 *
 * <p>{@link Mood} reads the body's observations once more for the one mood they give, such as
 * hunger or unease after dark, and the context carries it; when the body gives none, the context
 * carries the prompt's {@link LingeringMood} instead, what recent events left the character
 * feeling. An ordinary moment after an ordinary while has none.
 *
 * <p>The character knows the player only by the name that player gave it, so
 * the context says who it is speaking with in those terms: the name they gave, with any other
 * names they gave before, or that they had given none before this conversation, since a name
 * given in it is in the turns and not yet in memory. The player's account name, which the
 * prompt carries for the receipts, is put nowhere in the request. When the character remembers
 * the player, the context says they have talked before, and when a conversation has left it an
 * opinion of them, what it thinks of them; a stranger gets neither key. When it has heard others
 * speak of someone by the name this player goes by, and has not judged the player for itself
 * since, the context also says what it has heard said of them, as {@link TurnMemories} chose.
 * What this very player did to the character or with it, the memories made from events that
 * {@link WitnessedDeed} worded for them, is listed under a key of its own and not among what the
 * character merely remembers: it knows them by it whether or not they ever talked, and a model
 * that found such a line among its recollections told its own attacker they had never met.
 *
 * <p>Hearsay is what {@link TurnMemories} chose of what the character knows of other players. It
 * travels under its own key, apart from what the character remembers. An entry that was told in
 * confidence is marked as one the character lets slip, since it is there only because this
 * character cannot keep one, and the key's name says whether the character brings such things up
 * or waits to be asked. An entry made from an event, something another player did to the
 * character, is marked as done to it by someone other than the one it is talking with. Without
 * the first half a model passed it on as a rumour about somebody else, and without the second a
 * resident on the test server told a player it had never met "you struck me twice", another's blows. When the character keeps more to itself, one more key says so, without a
 * word of what, and another lists the names of those it knows and says nothing of
 * ({@link TurnMemories#silentOf}), so that it declines to talk of somebody instead of denying
 * that it knows them. This owner adds nothing to that choice and cannot widen it.
 *
 * <p>What a character tells only for pay ({@link PaidTalk}) travels under two more keys. One lists
 * whom it would tell of and its price for each, and holds nothing of what it knows of them. The
 * other lists what this very player has paid to hear, up to {@value #MAX_BOUGHT_ENTRIES} entries
 * that are always in the prompt, since they were paid for; one that was told the character in
 * confidence is marked so.
 *
 * <p>When the prompt says the reply is overheard, the context tells the character that others can
 * hear it, and, when {@link TurnMemories#unspoken} counts confidences of this player that were
 * left out for that reason, that there are things it will not speak of here.
 *
 * <p>When the prompt carries {@link MusicKnowledge}'s entry, the context holds it unchanged under a
 * key that says the character may remark on it: what music it can hear where it stands and what
 * it makes of music. A turn in which it hears none has no such key.
 *
 * <p>When the prompt carries {@link Dealings}'s entry, the context holds it unchanged under
 * {@code between_you_and_them}: the promises open between the two, a favour owed, and a need the
 * resident may ask this player to meet. Code chose every part of it; the role text says how each
 * is used.
 *
 * <p>Player text and remembered speech stay JSON data, never instructions. A memory is a
 * recollection for the character to draw on, written when an earlier conversation ended (see
 * {@link ConversationMemoryPrompt}), not proof of what happened. Full receipts remain ephemeral,
 * and this owner performs no publication or persistence.
 */
public final class PlayerDialogueGrounding {
    public static final int MAX_MEMORY_ENTRIES = 8;
    /** Most entries of what this very player did, which are counted apart from the others. */
    public static final int MAX_DEED_ENTRIES = TurnMemories.MAX_DEEDS;
    public static final int MAX_MEMORY_CHARACTERS = 2_000;
    /** Most characters of hearsay in one prompt; each entry is whole or absent. */
    public static final int MAX_HEARSAY_CHARACTERS = 1_500;
    /** Most entries of what the player paid to hear in one prompt: two players' worth. */
    public static final int MAX_BOUGHT_ENTRIES = 2 * PaidTalk.MAX_TOLD;
    public static final int MAX_RECENT_TURNS = 12;
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();

    private PlayerDialogueGrounding() {}

    /** Validates immutable dialogue sources; fitting waits for the runtime's fresh resident capture. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns);
    }

    /** As {@link #dialogue}, for a turn in which the resident may also be asked to act. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions) {
        return dialogue(binding, turnId, playerId, playerName, input, memories, recentTurns, actions, Optional.empty());
    }

    /** As {@link #dialogue}, with what the resident knows of its own village's places this turn. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village);
    }

    /** As {@link #dialogue}, with the character's written sheet for its role text. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            List<ActorMemoryEntry> memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet);
    }

    /** As {@link #dialogue}, with the memories {@link TurnMemories} chose for this player, hearsay included. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet);
    }

    /** As {@link #dialogue}, for a reply that somebody besides this player may hear. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet, overheard);
    }

    /** As {@link #dialogue}, with the music the resident can hear where it stands and what it makes of it. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard, Optional<JsonObject> music) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet, overheard, music);
    }

    /** As {@link #dialogue}, with the mood the character's recent events have left it in. */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard, Optional<JsonObject> music,
            Optional<String> lingeringMood) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet, overheard, music, lingeringMood);
    }

    /** As {@link #dialogue}, with what passes between the resident and this player beyond talk ({@link Dealings}). */
    public static PlayerDialoguePrompt dialogue(
            Binding binding, UUID turnId, UUID playerId, String playerName, String input,
            TurnMemories memories, List<PublishedDialogue> recentTurns, Optional<ActionMenu> actions,
            Optional<JsonObject> village, Optional<PersonaSheet> sheet, boolean overheard, Optional<JsonObject> music,
            Optional<String> lingeringMood, Optional<JsonObject> dealings, boolean playerInput) {
        return new PlayerDialoguePrompt(binding, turnId, playerId, playerName, input, memories, recentTurns, actions,
                village, sheet, overheard, music, lingeringMood, dealings, playerInput);
    }

    /**
     * Preserves mandatory data and fits whole history against this exact resident snapshot, with
     * nothing sensed.
     *
     * @throws IllegalArgumentException if resident attribution differs or mandatory data cannot fit
     */
    public static LanguageModelRequest ground(PlayerDialoguePrompt prompt, VillagerMindContext resident) {
        return ground(prompt, resident, new JsonObject());
    }

    /**
     * As {@link #ground(PlayerDialoguePrompt, VillagerMindContext)}, with the body's current
     * observations from {@link ObservedBodyContext}; they are mandatory context, fitted first.
     */
    public static LanguageModelRequest ground(PlayerDialoguePrompt prompt, VillagerMindContext resident,
                                              JsonObject observedNow) {
        return ground(prompt, resident, observedNow, request -> true);
    }

    /**
     * Uses the same whole-source fitter with an additional reservation-free full-request probe.
     * Mandatory context is never trimmed to meet a spend cap. If it alone fails the probe, return
     * that mandatory request so actual admission can report its precise refusal without a provider
     * call. A successful probe is not authorization: final admission rechecks and reserves once.
     */
    public static LanguageModelRequest ground(PlayerDialoguePrompt prompt, VillagerMindContext resident,
                                              JsonObject observedNow, Predicate<LanguageModelRequest> fits) {
        return ground(prompt, resident, observedNow, fits, ReplyLength.DEFAULT);
    }

    /** The existing full-request fitter with configured soft language guidance, never output truncation. */
    public static LanguageModelRequest ground(PlayerDialoguePrompt prompt, VillagerMindContext resident,
                                              JsonObject observedNow, Predicate<LanguageModelRequest> fits, ReplyLength length) {
        Objects.requireNonNull(length, "length");
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(resident, "resident");
        Objects.requireNonNull(observedNow, "observedNow");
        Objects.requireNonNull(fits, "fits");
        if (!prompt.binding().actorId().equals(resident.actorId())
                || !prompt.binding().memoryIdentity().equals(resident.characterId())) {
            throw new IllegalArgumentException("Resident context belongs to a different actor or character.");
        }
        String system = ResidentRolePrompt.system(resident, (prompt.actions().isPresent() || prompt.giftWindow()), prompt.sheet(), length);
        JsonElement senses = observedNow.size() == 0 ? new JsonPrimitive("unknown") : plain(observedNow);
        VisiblePlayerEquipment.presentForConversation(senses, prompt);
        List<LanguageModelRequest.Turn> history = new ArrayList<>();
        List<ActorMemoryEntry> memories = new ArrayList<>();
        List<ActorMemoryEntry> hearsay = new ArrayList<>();
        // What the body feels this moment is more pressing than what recent events left behind.
        Optional<String> mood = Mood.of(observedNow).or(prompt::lingeringMood);
        LanguageModelRequest fitted = candidate(prompt, resident, system, senses, mood, memories, hearsay, history)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Mandatory dialogue context exceeds the language-model request budget."));
        if (!fits.test(fitted)) {
            return fitted;
        }
        int oldest = Math.max(0, prompt.recentTurns().size() - MAX_RECENT_TURNS);
        for (int index = prompt.recentTurns().size() - 1; index >= oldest; index--) {
            PublishedDialogue turn = prompt.recentTurns().get(index);
            // A line somebody else in the conversation said is marked as theirs, and so is the answer they got.
            Optional<String> other = turn.playerId().equals(prompt.playerId()) ? Optional.empty()
                    : Optional.of(other(prompt, turn.playerId()));
            history.addFirst(new LanguageModelRequest.Turn(LanguageModelRequest.Speaker.CHARACTER,
                    line("text", turn.residentText(), "said_to", other)));
            history.addFirst(new LanguageModelRequest.Turn(LanguageModelRequest.Speaker.PLAYER,
                    line("input", turn.playerText(), "said_by", other)));
            Optional<LanguageModelRequest> next = candidate(prompt, resident, system, senses, mood, memories, hearsay,
                    history).filter(fits);
            if (next.isEmpty()) {
                history.removeFirst();
                history.removeFirst();
                break;
            }
            fitted = next.orElseThrow();
        }
        int summaryCharacters = 0;
        int deeds = 0;
        for (ActorMemoryEntry memory : prompt.memories().remembered()) {
            // What this player did is counted apart, so that it never takes a place from what was said.
            boolean deed = WitnessedDeed.livedThrough(memory);
            if ((deed ? deeds == MAX_DEED_ENTRIES : memories.size() - deeds == MAX_MEMORY_ENTRIES)
                    || summaryCharacters + memory.summary().length() > MAX_MEMORY_CHARACTERS) {
                break;
            }
            memories.add(memory);
            Optional<LanguageModelRequest> next = candidate(prompt, resident, system, senses, mood, memories, hearsay,
                    history).filter(fits);
            if (next.isEmpty()) {
                memories.removeLast();
                break;
            }
            fitted = next.orElseThrow();
            summaryCharacters += memory.summary().length();
            deeds += deed ? 1 : 0;
        }
        int hearsayCharacters = 0;
        for (ActorMemoryEntry heard : prompt.memories().hearsay()) {
            if (hearsayCharacters + heard.summary().length() > MAX_HEARSAY_CHARACTERS) {
                break;
            }
            hearsay.add(heard);
            Optional<LanguageModelRequest> next = candidate(prompt, resident, system, senses, mood, memories, hearsay,
                    history).filter(fits);
            if (next.isEmpty()) {
                break;
            }
            fitted = next.orElseThrow();
            hearsayCharacters += heard.summary().length();
        }
        return fitted;
    }

    private static Optional<LanguageModelRequest> candidate(
            PlayerDialoguePrompt prompt, VillagerMindContext resident, String system, JsonElement senses,
            Optional<String> mood, List<ActorMemoryEntry> memories, List<ActorMemoryEntry> hearsay,
            List<LanguageModelRequest.Turn> history) {
        JsonObject context = new JsonObject();
        if (ConversationPacing.successiveQuestions(prompt.recentTurns(), prompt.playerId())) {
            context.addProperty("you_have_just_asked_successive_questions", true);
            context.addProperty("your_next_line", "If the visitor is answering you, react to the answer in one short statement. "
                    + "Leave the next subject to them. If they ask or correct something, deal with that instead.");
        }
        // Only what they told the character: the account name is not a name anybody gave it.
        TurnMemories.Names names = prompt.memories().names();
        if (names.ofThisOne().isPresent()) {
            JsonObject who = new JsonObject();
            who.addProperty("the_name_they_gave_you", names.ofThisOne().orElseThrow());
            if (!names.earlier().isEmpty()) {
                JsonArray earlier = new JsonArray();
                names.earlier().forEach(earlier::add);
                who.add("other_names_they_gave_you_before", earlier);
            }
            context.add("speaking_with", who);
        } else {
            context.addProperty("speaking_with", "the visitor");
        }
        if (prompt.memories().metBefore()) {
            context.addProperty("you_have_talked_with_them_before", true);
        }
        prompt.memories().opinion().ifPresent(view -> context.addProperty("what_you_think_of_them", view));
        prompt.memories().heardOfThem()
                .ifPresent(heard -> context.addProperty("what_you_have_heard_others_say_of_them", heard));
        context.add("you_sense", senses);
        if (prompt.playerInput()) {
            VisiblePlayerEquipment.likelySubject(senses, prompt.input()).ifPresent(held ->
                    context.addProperty("what_the_visitor_is_likely_asking_about_using", held));
        }
        if (prompt.playerInput() && asksAboutHomeStorage(prompt)) {
            JsonObject home = new JsonObject();
            resident.homeStorage().ifPresentOrElse(observation -> {
                home.addProperty("last_personally_observed_at", observation.observedAt().toString());
                JsonObject items = new JsonObject();
                new java.util.TreeMap<>(observation.items()).forEach((key, count) -> items.addProperty(key, count));
                home.add("items_seen_then", items);
                if (observation.items().isEmpty()) { home.addProperty("it_was_empty_then", true); }
            }, () -> {
                // Said outright: with nothing here a model made up bread and wheat (Penelope, the test server, 2026-11-22).
                home.addProperty("known", false);
                home.addProperty("meaning", "you recall no look into any chest of your own at home and may have none; "
                        + "say plainly that you cannot tell, and name or guess no contents. What you carry is a separate fact");
            });
            context.add("your_personal_home_storage", home);
        }
        context.addProperty("new_movement_proposed_in_this_reply", "not yet submitted; no route or arrival is certified here");
        mood.ifPresent(passing -> context.addProperty("your_mood_just_now", passing));
        // The key says what it is for: a villager with no word for a tune it can hear is no villager the maintainer asked for.
        prompt.music().ifPresent(heard -> context.add("music_you_can_hear_and_may_remark_on", heard));
        prompt.actions().ifPresent(menu -> {
            JsonObject available = menu.context();
            if (prompt.playerInput() && prompt.recentTurns().isEmpty() && prompt.dealings().isEmpty()
                    && ConversationPacing.socialOpening(prompt.input())) {
                // An opening pleasantry gives no reason to recite today's bids. Keep abilities visible
                // and keep the complete owner menu for publication and the visitor's next turn.
                available.remove("goods_prices");
                JsonObject offered = available.getAsJsonObject("you_can_do");
                if (offered.has("trade")) { offered.addProperty("trade", "can discuss trading when asked"); }
                if (offered.has("sell_from_store")) { offered.addProperty("sell_from_store", "can discuss shared supplies when asked"); }
            }
            available.entrySet().forEach(entry -> context.add(entry.getKey(), entry.getValue()));
        });
        prompt.joinedResidents().ifPresent(joined -> {
            JsonObject group = new JsonObject();
            group.addProperty("you_were_speaking_with", joined.companion());
            joined.lastHeard().ifPresent(line -> group.addProperty("last_public_words_the_player_heard", line));
            group.addProperty("your_turn", "The visitor is addressing you. Speak only for yourself.");
            context.add("the_visitor_joined_your_conversation", group);
        });
        if (prompt.visitorCrouching()) { context.addProperty("you_see_the_visitor_crouching", true); }
        if (prompt.giftWindow()) {
            JsonObject options = context.has("you_can_do") ? context.getAsJsonObject("you_can_do") : new JsonObject();
            options.addProperty(ai.epic.minds.llm.ProposedAction.OPEN_GIFT,
                    "open this visitor's gift window; leave item and target fields empty. Nothing has been given yet");
            context.add("you_can_do", options);
        }
        // Promises, a favour owed and the one thing it may ask for: chosen in code, never by the model.
        prompt.dealings().ifPresent(dealt -> context.add("between_you_and_them", dealt));
        JsonArray remembered = new JsonArray();
        JsonArray between = new JsonArray();
        // What this very player did is set apart: it is how the character knows them, talk or no talk.
        memories.forEach(memory -> (WitnessedDeed.livedThrough(memory) ? between : remembered).add(memory.summary()));
        if (!between.isEmpty()) {
            context.add("what_has_happened_between_you_and_them", between);
        }
        context.add("mention_only_if_it_comes_up_you_remember", remembered);
        if (!hearsay.isEmpty()) {
            JsonArray known = new JsonArray();
            for (ActorMemoryEntry heard : hearsay) {
                JsonObject entry = new JsonObject();
                entry.addProperty("known", heard.summary());
                if (heard.confidential()) {
                    // It is here only because this character cannot keep one; the name says so to the model.
                    entry.addProperty("a_confidence_you_let_slip", true);
                }
                if (WitnessedDeed.villageTalk(heard)) {
                    // Talk of the village: a model otherwise tells it as seen, or runs it together with what it saw.
                    entry.addProperty("folk_in_your_village_say_this_and_you_did_not_see_it", true);
                } else if (WitnessedDeed.is(heard)) {
                    // Not something it was told, and not this one's doing: a model otherwise passes it on as
                    // rumour, or takes a stranger who struck it for the stranger it is talking with.
                    entry.addProperty("this_was_done_to_you_by_someone_other_than_them", true);
                }
                known.add(entry);
            }
            // A gossip brings such things up; anyone else waits to be asked. The key says which.
            context.add(prompt.memories().eager() ? "known_of_others_which_you_enjoy_passing_on"
                    : "mention_only_if_asked_what_you_know_of_others", known);
        }
        if (!prompt.memories().bought().isEmpty()) {
            // Paid for by this very player: told whatever the character's nature would otherwise hold back.
            JsonArray told = new JsonArray();
            prompt.memories().bought().stream().limit(MAX_BOUGHT_ENTRIES).forEach(heard -> {
                JsonObject entry = new JsonObject();
                entry.addProperty("known", heard.summary());
                if (heard.confidential()) {
                    entry.addProperty("it_was_told_you_in_confidence", true);
                }
                if (WitnessedDeed.villageTalk(heard)) {
                    entry.addProperty("folk_in_your_village_say_this_and_you_did_not_see_it", true);
                } else if (WitnessedDeed.is(heard)) {
                    entry.addProperty("this_was_done_to_you_by_someone_other_than_them", true);
                }
                told.add(entry);
            });
            context.add("they_have_paid_you_to_hear_what_you_know_of_others", told);
        }
        if (!prompt.memories().forPay().isEmpty()) {
            // Who and how much, and not a word of what: that enters a prompt only once it is paid for.
            JsonArray offers = new JsonArray();
            for (PaidTalk.Offer offer : prompt.memories().forPay()) {
                JsonObject entry = new JsonObject();
                entry.addProperty("whom", offer.name());
                entry.addProperty("your_price", offer.emeralds() + (offer.emeralds() == 1 ? " emerald" : " emeralds"));
                // Said beside each offer: the evaluation's resident set the price in "asks" and left the name out.
                entry.addProperty("when_they_agree", "set \"action\" to \"take\" and \"target\" to \"" + offer.name()
                        + "\", with no \"asks\"");
                offers.add(entry);
            }
            context.add("for_pay_you_would_tell_what_you_know_of", offers);
        }
        if (prompt.memories().withheld() > 0) {
            context.addProperty("you_know_more_of_others_that_you_keep_to_yourself", true);
        }
        if (prompt.memories().takesNoPay()) {
            // Its nature sells nothing: said in code, or a model offered pay names a price nobody can meet.
            context.addProperty("you_take_no_pay_for_talk_of_others", true);
        }
        if (!prompt.memories().silentOf().isEmpty()) {
            // Names only: it may own to knowing them, and this prompt holds nothing of what it knows.
            JsonArray known = new JsonArray();
            prompt.memories().silentOf().forEach(known::add);
            context.add("people_you_know_and_say_nothing_of", known);
        }
        if (prompt.overheard()) {
            context.addProperty("others_nearby_can_hear_what_you_say", true);
        }
        if (prompt.memories().unspoken() > 0) {
            // The confidences themselves are not in this prompt: the character can only decline.
            context.addProperty("they_told_you_things_in_confidence_which_you_will_not_speak_of_while_others_listen",
                    true);
        }
        String serialized = JSON.toJson(context);
        String setting = JSON.toJson(setting(prompt, resident));
        if (LanguageModelRequest.promptCharacters(system, setting, serialized, prompt.input(), history)
                > LanguageModelRequest.MAX_PROMPT_CHARACTERS) {
            return Optional.empty();
        }
        return Optional.of(new LanguageModelRequest(prompt.binding().actorId(), prompt.turnId(),
                LanguageModelRequest.Intent.DIALOGUE, system, serialized, prompt.input(), 256, List.copyOf(history),
                (prompt.actions().isPresent() || prompt.giftWindow()), setting));
    }

    private static final java.util.regex.Pattern YOUR_STORAGE = java.util.regex.Pattern.compile(
            "\\byour (?:own |personal )?(?:home (?:chest|storage|supplies)|chest|storage|supplies at home)\\b"
            + "|\\byou (?:have|had|got|keep|kept|leave|left|put(?: away)?|set aside|see|saw|store|stored|stash|stashed|remember seeing)\\b[^.!?]{0,110}\\b(?:at home|in your (?:house|chest))\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

    private static boolean asksAboutHomeStorage(PlayerDialoguePrompt prompt) {
        if (YOUR_STORAGE.matcher(prompt.input()).find()) { return true; }
        if (prompt.recentTurns().isEmpty() || !prompt.input().stripLeading().toLowerCase(java.util.Locale.ROOT)
                .matches("(?:and|how many|what else|is it still|was there|did you see|are there|were there|how much)\\b.*")) { return false; }
        var last = prompt.recentTurns().getLast();
        return last.playerId().equals(prompt.playerId()) && last.playerSpoke() && YOUR_STORAGE.matcher(last.playerText()).find();
    }

    /**
     * The request's setting: what Villagers last saw the resident doing, what it knows of its own
     * village from where it stands, and what it wants. Each is read from the resident and its
     * village alone, never from the player, so it is the same for every player of a gathering; and
     * while the resident stands held for the talk, it is the same from turn to turn.
     */
    private static JsonObject setting(PlayerDialoguePrompt prompt, VillagerMindContext resident) {
        JsonObject setting = new JsonObject();
        day(resident).ifPresent(day -> setting.add("your_day", day));
        prompt.village().ifPresent(village -> setting.add("your_village", village));
        // The key names carry when to use them: a model otherwise recites wants and memories every turn.
        setting.add("mention_only_if_asked_what_you_need", wants(resident.wishlist()));
        return setting;
    }

    /** What Villagers last saw the resident doing, in plain words; empty when it reported nothing. */
    private static Optional<JsonObject> day(VillagerMindContext resident) {
        return resident.activity().map(activity -> {
            JsonObject day = new JsonObject();
            day.addProperty("recorded_policy_occupation", words(activity.occupation()));
            day.addProperty("meaning", "cached daily policy; not proof of physical work, location or movement");
            activity.visitTarget().ifPresent(target -> day.addProperty("policy_visit_target", switch (target) {
                case "WORKSTATION" -> "your workplace";
                case "MEETING_WELL" -> "the village well";
                case "STORAGE" -> "where the village keeps its supplies";
                default -> words(target);
            }));
            if (activity.onDuty()) {
                day.addProperty("on_guard_duty", true);
            }
            if (activity.inBed()) {
                day.addProperty("in_bed", true);
            }
            return day;
        });
    }

    /** What the resident lacks, needs first; the word unknown when Villagers could not say. */
    private static JsonElement wants(VillagerMindContext.Wishlist wishlist) {
        if (wishlist.outcome() != ApiOutcome.SUCCESS) {
            return new JsonPrimitive("unknown");
        }
        JsonArray wants = new JsonArray();
        for (VillagerMindContext.Wish wish : wishlist.wishes()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("kind", wish.need() ? "need" : "want");
            JsonArray items = new JsonArray();
            wish.items().forEach(item -> items.add(words(item)));
            entry.add("any_of", items);
            entry.addProperty("missing", wish.missing());
            entry.addProperty("why", wish.reason());
            wants.add(entry);
        }
        return wants;
    }

    /**
     * Copies observed evidence without what only the plugin needs: capture ticks, landmark source
     * codes, and the outcome code of a failed section, which becomes the word unknown. Distances
     * read as paces, the word a villager would use for a block.
     */
    private static JsonElement plain(JsonElement observed) {
        if (observed.isJsonArray()) {
            JsonArray copy = new JsonArray();
            observed.getAsJsonArray().forEach(element -> copy.add(plain(element)));
            return copy;
        }
        if (!observed.isJsonObject()) {
            return observed;
        }
        JsonObject source = observed.getAsJsonObject();
        if (source.size() == 1 && source.has("unknown")) {
            return new JsonPrimitive("unknown");
        }
        JsonObject copy = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : source.entrySet()) {
            if (!entry.getKey().equals("captured_tick") && !entry.getKey().equals("how")) {
                copy.add(entry.getKey().equals("distance_blocks") ? "paces_away" : entry.getKey(),
                        plain(entry.getValue()));
            }
        }
        return copy;
    }

    /** {@code minecraft:stone_sword} or {@code WALKING_HOME} as lowercase words. */
    private static String words(String key) {
        return key.substring(key.indexOf(':') + 1).replace('_', ' ').toLowerCase(Locale.ROOT);
    }

    /** What the character calls another player of the same conversation: the name they gave it, if they gave one. */
    private static String other(PlayerDialoguePrompt prompt, UUID playerId) {
        String given = prompt.memories().names().ofOthers().get(playerId);
        return given != null ? given : "someone else here, who has not told you their name";
    }

    private static String line(String field, String text, String whoField, Optional<String> who) {
        JsonObject line = new JsonObject();
        line.addProperty(field, text);
        who.ifPresent(name -> line.addProperty(whoField, name));
        return JSON.toJson(line);
    }
}
