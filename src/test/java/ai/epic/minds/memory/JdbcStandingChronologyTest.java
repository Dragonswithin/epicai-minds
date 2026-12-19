package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.minds.runtime.dialogue.ResidentRelations;
import ai.epic.minds.runtime.ingest.CoreEventMemoryPolicy;
import java.time.Instant;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Physical occurrence and actual dialogue time cannot be reversed by asynchronous SQL arrival. */
final class JdbcStandingChronologyTest {
    @Test void aLateSummaryOfEarlierTalkCannotLookLikeForgivenessOfALaterAttack() throws Exception {
        var data=new JdbcDataSource();data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var repository=new JdbcCharacterMemoryRepository(data,()->{});repository.initializeSchema();
        UUID actor=UUID.randomUUID(),character=UUID.randomUUID(),player=UUID.randomUUID();
        Instant at=Instant.parse("2026-11-17T16:00:00Z");
        repository.remember(entry(actor,character,player,"neutral",ConversationRecollection.REGARD,false,at,at),32);
        repository.remember(entry(actor,character,player,"A player struck me.",CoreEventMemoryPolicy.ATTACK_TOPIC,true,at.plusSeconds(20),at.plusSeconds(20)),32);
        repository.remember(entry(actor,character,player,"liked",ConversationRecollection.REGARD,false,at.plusSeconds(10),at.plusSeconds(30)),32);
        assertEquals(Optional.of(ConversationRecollection.Regard.DISLIKED),ResidentRelations.standing(
                repository.recall(character,128,Set.of(player)),player,false),"late SQL completion is not a later conversation");
    }
    @Test void aGenuinelyLaterConversationMayMoveFromDislikedOneStepWithoutDatabaseTimingInventingAnotherAttack() throws Exception {
        var data=new JdbcDataSource();data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var repository=new JdbcCharacterMemoryRepository(data,()->{});repository.initializeSchema();
        UUID actor=UUID.randomUUID(),character=UUID.randomUUID(),player=UUID.randomUUID();
        Instant at=Instant.parse("2026-11-17T16:00:00Z");
        var attack=entry(actor,character,player,"A player struck me.",CoreEventMemoryPolicy.ATTACK_TOPIC,true,
                at.plusSeconds(20),at.plusSeconds(60));
        repository.remember(entry(actor,character,player,"neutral",ConversationRecollection.REGARD,false,
                at.plusSeconds(40),at.plusSeconds(50)),32);
        repository.remember(attack,32); // Delayed ingestion is not a new physical blow after the later talk.
        assertEquals(Optional.of(ConversationRecollection.Regard.NEUTRAL),ResidentRelations.standing(
                repository.recall(character,128,Set.of(player)),player,false));
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(attack,32));
        repository.remember(entry(actor,character,UUID.randomUUID(),"A player struck me.",CoreEventMemoryPolicy.ATTACK_TOPIC,true,
                at.plusSeconds(70),at.plusSeconds(70)),32);
        assertEquals(Optional.of(ConversationRecollection.Regard.NEUTRAL),ResidentRelations.standing(
                repository.recall(character,128,Set.of(player)),player,false),"another player's blow is not this player's");
        assertTrue(ResidentRelations.standing(repository.recall(UUID.randomUUID(),128,Set.of(player)),player,false).isEmpty());
    }

    private static ActorMemoryEntry entry(UUID actor,UUID character,UUID player,String text,String topic,boolean event,
            Instant occurred,Instant committed) {
        return new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),event?
                ActorMemorySource.Kind.OBSERVED_EVENT:ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,occurred),
                text,committed,Optional.of(player),Optional.of(topic),false,Optional.empty());
    }
}
