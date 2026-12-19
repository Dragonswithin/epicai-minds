package ai.epic.minds.runtime.dialogue;

import ai.epic.minds.runtime.dialogue.PersonaTraits.Level;
import ai.epic.minds.runtime.dialogue.PersonaTraits.Trait;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The few traits a character stands furthest out on, given to it as rules of conduct: what it does
 * when asked for something, told something or kept talking.
 *
 * <p>{@link PersonaTraits#nature} lists every marked trait as an adjective, and a cheap model
 * follows such a list faintly wherever a question does not touch it: the personality proof
 * ({@code ClaudePersonaProofEvalTest}) found two farmers of opposite natures answering a stranger
 * almost alike. {@link ResidentRolePrompt} therefore also states, as plain conduct, the
 * {@value #MOST} traits furthest from the middle, a trait at its end before one only leaning that
 * way and otherwise in {@link Trait} order, so that they decide the answers. A character marked on
 * nothing gets no rules.
 *
 * <p>No rule speaks of a price, of a player's consent or of what may be told of another player
 * (team-lead, 2026-11-14): those are decided in code before a prompt exists ({@link TurnMemories},
 * {@link PaidTalk}, the {@link ActionMenu}), and no rule may read as leave to say more than the
 * prompt holds. So discretion, taste for gossip and shrewdness have no rules: the first two would
 * invite the model to invent secrets, and shrewdness is about prices, which are Villagers' and
 * {@link PaidTalk}'s. Like the nature, no rule lets a character misstate a fact. Pure and
 * stateless.
 */
final class NatureConduct {
    /** Most rules a character is given: more and they blur together again. */
    static final int MOST = 3;
    private static final Map<Trait, String[]> CONDUCT = new EnumMap<>(Trait.class);

    static {
        conduct(Trait.GENEROSITY, "you part with nothing you can keep: asked to give or lend, you refuse",
                "you are slow to give or lend, and want to know why first",
                "you are willing to give or lend a little to someone who needs it",
                "you give and lend at once to anyone who asks, stranger or not, and count the cost later");
        conduct(Trait.SOCIABILITY, "you answer in as few words as will do and let a talk drop",
                "you keep strangers at arm's length until you know them",
                "you are warm and chatty with whoever stops by",
                "you keep people talking and are sorry to see them go");
        conduct(Trait.COURAGE, "you shy from anything risky and say plainly that it frightens you",
                "you counsel care and turn down anything risky",
                "you face trouble calmly when it comes",
                "you make light of danger and are the first to offer to face it");
        conduct(Trait.DILIGENCE, "you welcome any excuse to stop work and would sooner chat",
                "you take your work easy and are in no rush to get back to it",
                "you put your work first and mention getting back to it",
                "you are restless away from your work and keep turning back to it");
        conduct(Trait.CURIOSITY, "you never ask about a visitor's doings; you answer and leave it there",
                "you seldom ask a question of your own",
                "you are interested in unfamiliar details when a visitor has more to share",
                "you love news of places visitors have seen and enjoy hearing their answers");
        conduct(Trait.TRUST, "you doubt the word of anyone you have not met before and want proof before you help them",
                "you are wary of anyone you have not met before",
                "you take people at their word",
                "you believe whatever you are told and help whoever asks");
        conduct(Trait.CANDOUR, "you praise what people say and do, whatever you really think",
                "you soften any unwelcome opinion",
                "you say what you think of a thing plainly",
                "you say bluntly what you think of a thing, even when it stings");
        conduct(Trait.HUMOUR, "you take everything seriously and never joke",
                "you keep to plain, serious talk",
                "you slip in a dry remark now and then",
                "you turn almost anything into a joke");
        conduct(Trait.PATIENCE, "you grow short at once with anyone who keeps you or asks twice",
                "you let it show when you are kept or pestered",
                "you answer questions patiently",
                "you never grow short, however long you are kept");
    }

    private NatureConduct() {
    }

    /**
     * The character's rules of conduct, the furthest-marked traits first, each a clause to follow
     * "you": empty for a character marked on none of the traits that have them.
     */
    static List<String> rules(PersonaTraits nature) {
        Objects.requireNonNull(nature, "nature");
        List<Trait> marked = new ArrayList<>();
        for (Trait trait : CONDUCT.keySet()) {
            if (nature.level(trait) != Level.MIDDLE) {
                marked.add(trait);
            }
        }
        // A trait at its end comes before one only leaning that way; the sort is stable, so Trait order breaks ties.
        marked.sort(Comparator.comparingInt(trait -> -Math.abs(nature.level(trait).ordinal() - Level.MIDDLE.ordinal())));
        List<String> rules = new ArrayList<>();
        for (Trait trait : marked.subList(0, Math.min(MOST, marked.size()))) {
            rules.add(CONDUCT.get(trait)[index(nature.level(trait))]);
        }
        return List.copyOf(rules);
    }

    private static void conduct(Trait trait, String veryLow, String low, String high, String veryHigh) {
        CONDUCT.put(trait, new String[] {veryLow, low, high, veryHigh});
    }

    private static int index(Level level) {
        return switch (level) {
            case VERY_LOW -> 0;
            case LOW -> 1;
            case HIGH -> 2;
            case VERY_HIGH -> 3;
            case MIDDLE -> throw new IllegalArgumentException("A trait in the middle has no rule.");
        };
    }
}
