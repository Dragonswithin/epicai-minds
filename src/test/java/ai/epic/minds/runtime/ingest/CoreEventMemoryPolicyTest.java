package ai.epic.minds.runtime.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.minds.memory.ActorMemoryEntry;
import ai.epic.minds.memory.ActorMemorySource;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Offline checks of which Core events residents remember, their lines and coalescing ids,
 * a player's witnessed building among them.
 *
 * <p>Events are built from Core's public records only; no Core runtime, Paper server or
 * database is involved.
 */
final class CoreEventMemoryPolicyTest {
    private static final Instant NOON = Instant.parse("2026-10-22T12:00:00Z");
    private final ActorId actor = ActorId.random();
    private final UUID player = UUID.randomUUID();
    private final UUID character = UUID.randomUUID();

    @Test
    void playerAttackIsStoredWithItsPlayerButWithoutANameAndPlayerUseIsNotRemembered() {
        CoreEventMemoryPolicy.Observation attack = CoreEventMemoryPolicy.observe(event(CoreEventKind.INTERACTION,
                new CoreEventDetail.PlayerInteraction(player, CoreEventDetail.InteractionAction.ATTACK), NOON)).orElseThrow();
        assertEquals("A player attacked me.", attack.summary());
        assertEquals(Optional.of("danger"), attack.topic(), "a line about a player has a topic for the gossip rule");
        assertTrue(ai.epic.minds.memory.ConversationMemory.TOPICS.containsAll(
                List.of(CoreEventMemoryPolicy.ATTACK_TOPIC, ExchangeMemoryPolicy.EXCHANGE_TOPIC)));
        assertEquals(Optional.of(player), attack.playerId());

        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.INTERACTION,
                new CoreEventDetail.PlayerInteraction(player, CoreEventDetail.InteractionAction.USE), NOON)).isEmpty());
    }

    @Test
    void reflexEpisodesBecomeTheirOwnLines() {
        assertEquals("I had to run from a threat.", line(reflex(ReflexEpisodeKind.THREAT_FLIGHT, true, null), null));
        assertEquals("I drove off a threat while on guard.",
                line(reflex(ReflexEpisodeKind.GUARD_ENGAGEMENT, false, "threat_gone"), null));
        assertEquals("I had to fall back from a fight.",
                line(reflex(ReflexEpisodeKind.GUARD_ENGAGEMENT, false, "retreat"), null));
        assertEquals("I nearly drowned but got back to air.",
                line(reflex(ReflexEpisodeKind.BREATHING_RECOVERY, false, "escaped"), "drowning"));
        assertEquals("I caught fire and got clear of it.",
                line(reflex(ReflexEpisodeKind.HARM_EGRESS, false, "escaped"), "alight"));
        assertEquals("I got clear of something that was hurting me.",
                line(reflex(ReflexEpisodeKind.HARM_EGRESS, false, "escaped"), "contact"));
    }

    @Test
    void routineEpisodesAndMechanicsAreDropped() {
        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.STATE,
                reflex(ReflexEpisodeKind.THREAT_FLIGHT, false, "unseen"), NOON)).isEmpty());
        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.STATE,
                reflex(ReflexEpisodeKind.GUARD_ENGAGEMENT, true, null), NOON)).isEmpty());
        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.STATE,
                reflex(ReflexEpisodeKind.FOOD_RECOVERY, false, "escaped"), NOON)).isEmpty());
        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.NAVIGATION,
                new CoreEventDetail.NavigationEnded(NavigationState.ARRIVED, Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()), NOON)).isEmpty());
        assertTrue(CoreEventMemoryPolicy.observe(new CoreEvent(1, CoreEventKind.INTERACTION, Optional.empty(),
                Optional.empty(), "player_attacked", 1, NOON,
                Optional.of(new CoreEventDetail.PlayerInteraction(player, CoreEventDetail.InteractionAction.ATTACK)),
                UUID.randomUUID())).isEmpty());
    }

    @Test
    void bedWokenByDamageIsRemembered() {
        assertEquals("Something hurt me and woke me in my bed.", CoreEventMemoryPolicy.observe(
                event(CoreEventKind.CONTROL, new CoreEventDetail.BedWoken("damage"), NOON)).orElseThrow()
                .summary());
    }

    @Test
    void eachLineTellsWhatItLeavesBehindAndTheSameWordsAsTalkLeaveNothing() {
        assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.HURT), CoreEventMemoryPolicy.lingering(stored(
                event(CoreEventKind.INTERACTION, new CoreEventDetail.PlayerInteraction(player,
                        CoreEventDetail.InteractionAction.ATTACK), NOON))));
        assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.HURT), CoreEventMemoryPolicy.lingering(stored(
                event(CoreEventKind.CONTROL, new CoreEventDetail.BedWoken("damage"), NOON))));
        for (String harm : List.of("drowning", "alight", "contact")) {
            assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.HURT), CoreEventMemoryPolicy.lingering(stored(
                    reflexEvent(reflex(ReflexEpisodeKind.HARM_EGRESS, false, "escaped"), harm))));
        }
        assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.FRIGHT), CoreEventMemoryPolicy.lingering(stored(
                reflexEvent(reflex(ReflexEpisodeKind.THREAT_FLIGHT, true, null), null))));
        assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.FRIGHT), CoreEventMemoryPolicy.lingering(stored(
                reflexEvent(reflex(ReflexEpisodeKind.GUARD_ENGAGEMENT, false, "retreat"), null))));
        assertEquals(Optional.of(CoreEventMemoryPolicy.Lingering.PRIDE), CoreEventMemoryPolicy.lingering(stored(
                reflexEvent(reflex(ReflexEpisodeKind.GUARD_ENGAGEMENT, false, "threat_gone"), null))));
        assertEquals(Optional.empty(), CoreEventMemoryPolicy.lingering(stored(event(CoreEventKind.PERCEPTION,
                seen(12, 1, "minecraft:oak_planks"), NOON))), "building leaves nothing");

        ActorMemoryEntry said = new ActorMemoryEntry(actor.value(), character, new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, NOON), "I had to run from a threat.", NOON);
        assertEquals(Optional.empty(), CoreEventMemoryPolicy.lingering(said), "a conversation is not the event itself");
    }

    @Test
    void buildingAPlayerWasSeenAtIsStoredWithThatPlayerWhatTheyUsedAndWhereItWas() {
        CoreEventMemoryPolicy.Observation built = CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION,
                seen(12, 1, "minecraft:oak_planks,minecraft:glass_pane,minecraft:torch"), NOON)).orElseThrow();

        assertEquals("A player was building with oak planks and glass pane near me.", built.summary());
        assertEquals("A player was building with oak planks and glass pane by the village bell.",
                built.summary(Optional.of("by the village bell")));
        assertEquals(Optional.of(player), built.playerId());
        assertEquals(Optional.of("places"), built.topic());
        assertTrue(ai.epic.minds.memory.ConversationMemory.TOPICS.contains(CoreEventMemoryPolicy.BUILDING_TOPIC));
        assertEquals(Optional.of(new CoreEventMemoryPolicy.Spot(34.5, 83.5, -316.5)), built.spot());
        assertFalse(built.summary().matches(".*\\d.*"), "no count and no coordinate is remembered");

        assertEquals("A player was breaking stone near me.", line(seen(1, 9, "minecraft:stone")));
        assertEquals("A player was building and breaking, mostly dirt, near me.", line(seen(3, 3, "minecraft:dirt")));
        assertEquals("A player was building near me.", line(seen(4, 0, "")));
        assertEquals("A player was breaking blocks near me.", line(seen(0, 4, " ")));
    }

    @Test
    void aBlockOrTwoIsNotRememberedAndBuildingCoalescesByPlayerOverHalfAnHour() {
        assertTrue(CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION, seen(2, 1, "minecraft:torch"), NOON)).isEmpty());

        CoreEventMemoryPolicy.Observation first = CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION,
                seen(12, 0, "minecraft:oak_planks"), NOON)).orElseThrow();
        CoreEventMemoryPolicy.Observation later = CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION,
                seen(0, 30, "minecraft:stone"), NOON.plusSeconds(600))).orElseThrow();
        assertEquals(first.sourceId(character, NOON), later.sourceId(character, NOON.plusSeconds(600)),
                "one memory of a player's building for each half hour, whatever they went on to do");
        assertNotEquals(first.sourceId(character, NOON), first.sourceId(character, NOON.plusSeconds(1800)));
        CoreEventMemoryPolicy.Observation another = CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION,
                new CoreEventDetail.WitnessedBlockActivity(UUID.randomUUID(), 12, 0, "minecraft:oak_planks", 0, 64, 0, 10, 20),
                NOON)).orElseThrow();
        assertNotEquals(first.sourceId(character, NOON), another.sourceId(character, NOON), "another player is another memory");
    }

    @Test
    void sourceIdsCoalesceWithinOneWindowPerCharacterAndCounterpart() {
        CoreEventMemoryPolicy.Observation attack = CoreEventMemoryPolicy.observe(event(CoreEventKind.INTERACTION,
                new CoreEventDetail.PlayerInteraction(player, CoreEventDetail.InteractionAction.ATTACK), NOON)).orElseThrow();
        UUID first = attack.sourceId(character, NOON);
        assertEquals(first, attack.sourceId(character, NOON.plusSeconds(599)));
        assertNotEquals(first, attack.sourceId(character, NOON.plusSeconds(600)));
        assertNotEquals(first, attack.sourceId(UUID.randomUUID(), NOON));
        CoreEventMemoryPolicy.Observation other = CoreEventMemoryPolicy.observe(event(CoreEventKind.INTERACTION,
                new CoreEventDetail.PlayerInteraction(UUID.randomUUID(), CoreEventDetail.InteractionAction.ATTACK), NOON))
                .orElseThrow();
        assertNotEquals(first, other.sourceId(character, NOON));
    }

    private String line(CoreEventDetail detail, String reference) {
        return CoreEventMemoryPolicy.observe(new CoreEvent(1, CoreEventKind.STATE, Optional.of(actor),
                Optional.ofNullable(reference), "reflex", 1, NOON, Optional.of(detail), UUID.randomUUID()))
                .orElseThrow().summary();
    }

    private CoreEventDetail.WitnessedBlockActivity seen(int placed, int broken, String blocks) {
        return new CoreEventDetail.WitnessedBlockActivity(player, placed, broken, blocks, 34.5, 83.5, -316.5, 2080, 2196);
    }

    private String line(CoreEventDetail.WitnessedBlockActivity seen) {
        return CoreEventMemoryPolicy.observe(event(CoreEventKind.PERCEPTION, seen, NOON)).orElseThrow().summary();
    }

    /** The memory an event leaves, as event ingestion stores it. */
    private ActorMemoryEntry stored(CoreEvent event) {
        CoreEventMemoryPolicy.Observation seen = CoreEventMemoryPolicy.observe(event).orElseThrow();
        return new ActorMemoryEntry(actor.value(), character, new ActorMemorySource(seen.sourceId(character, NOON),
                ActorMemorySource.Kind.OBSERVED_EVENT, NOON), seen.summary(), NOON, seen.playerId(), seen.topic(), false, java.util.Optional.empty());
    }

    private CoreEvent reflexEvent(CoreEventDetail.ReflexEpisodeChanged reflex, String reference) {
        return new CoreEvent(1, CoreEventKind.STATE, Optional.of(actor), Optional.ofNullable(reference), "code", 1, NOON,
                Optional.of(reflex), UUID.randomUUID());
    }

    private static CoreEventDetail.ReflexEpisodeChanged reflex(ReflexEpisodeKind kind, boolean started, String outcome) {
        return new CoreEventDetail.ReflexEpisodeChanged(kind, started, Optional.ofNullable(outcome));
    }

    private CoreEvent event(CoreEventKind kind, CoreEventDetail detail, Instant at) {
        return new CoreEvent(1, kind, Optional.of(actor), Optional.empty(), "code", 1, at, Optional.of(detail),
                UUID.randomUUID());
    }
}
