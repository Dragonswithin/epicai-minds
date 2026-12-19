package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.minds.memory.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Occurrence time is not evidence that a particular source participated in a fold. */
final class MemoryFoldIdentityCoverageTest {
    @Test void aTimeOnlyLegacyFoldCannotHideAnUnfoldedMemoryAtTheSameConversationTime() {
        UUID actor=UUID.randomUUID(), character=UUID.randomUUID(), player=UUID.randomUUID();
        Instant when=Instant.parse("2026-11-17T12:00:00Z");
        var newest=new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,when),"They asked about the mill.",when,
                Optional.of(player),Optional.of("other"),false, java.util.Optional.empty());
        var fold=new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,when),"They tend sheep.",when,
                Optional.of(player),Optional.of(ConversationRecollection.ACQUAINTANCE),false, java.util.Optional.empty());
        assertFalse(MemoryFold.covers(fold,newest,player),"no exact participating source evidence exists");
    }

    @Test void exactFoldCoversOnlyParticipatingOlderSourcesEvenWhenAllTimesMatch() {
        UUID actor=UUID.randomUUID(), character=UUID.randomUUID(), player=UUID.randomUUID();
        Instant when=Instant.parse("2026-11-17T12:00:00Z");
        List<ActorMemoryEntry> raw=new ArrayList<>();
        for(int i=0;i<30;i++) raw.add(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,when),"They discussed ordinary subject "+i+".",when,
                Optional.of(player),Optional.of("other"),false,Optional.empty()));
        MemoryFold due=MemoryFold.due(raw,player).orElseThrow();
        var folded=new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,when),"They enjoy growing vegetables.",when,
                Optional.of(player),Optional.of(ConversationRecollection.ACQUAINTANCE),false,Optional.of(due.coveredSources()));
        for(int i=0;i<30;i++) assertEquals(i>=6,MemoryFold.covers(folded,raw.get(i),player),"exact source "+i);
        List<ActorMemoryEntry> recalled=new ArrayList<>(); recalled.add(folded); recalled.addAll(raw);
        assertTrue(MemoryFold.due(recalled,player).isEmpty());
        assertFalse(MemoryFold.covers(folded,raw.getLast(),UUID.randomUUID()));
        assertTrue(due.coveredSources().stream().noneMatch(id->due.context().contains(id.toString())),"no source identifiers in model context");
        // A later fold adds selected sources and preserves certified old suppression, without time inference.
        List<ActorMemoryEntry> newer=new ArrayList<>();
        for(int i=0;i<18;i++) newer.add(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,when),"They discussed a later subject "+i+".",when,
                Optional.of(player),Optional.of("other"),false,Optional.empty()));
        newer.addAll(recalled);
        MemoryFold again=MemoryFold.due(newer,player).orElseThrow();
        assertEquals(42,again.coveredSources().size());
        assertTrue(again.coveredSources().containsAll(due.coveredSources()));
        assertFalse(again.coveredSources().contains(newer.getFirst().source().sourceId()));
    }
}
