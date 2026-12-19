package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Lasting views and hidden relation facts must not turn neutral merely because unrelated prose was kept. */
final class JdbcPersonalStandingRetentionTest {
    private final UUID actor=UUID.randomUUID(), character=UUID.randomUUID(), person=UUID.randomUUID();
    private JdbcCharacterMemoryRepository repository;
    private long second;
    @BeforeEach void setup() throws Exception {
        var data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository=new JdbcCharacterMemoryRepository(data,()->{}); repository.initializeSchema();
    }
    @Test void lastingOpinionIsRecalledForItsPersonBeyondTheOrdinaryProseWindow() throws Exception {
        var opinion=entry(person,ConversationRecollection.OPINION,"I think they are kind."); repository.remember(opinion,2);
        for(int i=0;i<6;i++) repository.remember(entry(person,"talk","A later conversation "+i),2);
        assertTrue(repository.recall(character,1,Set.of(person)).contains(opinion));
        assertFalse(repository.recall(UUID.randomUUID(),128,Set.of(person)).contains(opinion));
    }
    @Test void playerAndResidentRegardSurviveProseAndAreAvailableToBoundedGlobalSync() throws Exception {
        for(String topic:List.of(ConversationRecollection.REGARD,ConversationRecollection.RESIDENT_REGARD)) {
            UUID who=UUID.randomUUID();
            var first=entry(who,topic,"liked"); repository.remember(first,2);
            for(int i=0;i<8;i++)repository.remember(entry(who,"talk","An ordinary later topic "+i),2);
            assertTrue(repository.recall(character,1,Set.of()).contains(first),"global relation sync needs retained one-word state");
            var next=entry(who,topic,"disliked"); repository.remember(next,2);
            for(int i=0;i<4;i++)repository.remember(entry(who,"talk","Another later topic "+i),2);
            var read=repository.recall(character,1,Set.of());
            assertTrue(read.contains(next)); assertFalse(read.contains(first));
        }
    }
    @Test void globalMetadataIsNewestPerPersonRatherThanACrowdOfOnePersonsRevisions() throws Exception {
        for(int i=0;i<25;i++)repository.remember(entry(person,ConversationRecollection.REGARD,i%2==0?"liked":"neutral"),32);
        UUID other=UUID.randomUUID(); var theirs=entry(other,ConversationRecollection.REGARD,"disliked"); repository.remember(theirs,32);
        var read=repository.recall(character,1,Set.of());
        assertEquals(2,read.stream().filter(e->e.topic().filter(ConversationRecollection.REGARD::equals).isPresent()).count());
        assertTrue(read.contains(theirs));
    }
    @Test void hiddenStateStillForgetsWholePeopleAndCannotReturnViaDuplicateReceipt() throws Exception {
        var old=entry(person,ConversationRecollection.REGARD,"liked"); repository.remember(old,1);
        for(int i=0;i<65;i++) repository.remember(entry(UUID.randomUUID(),ConversationRecollection.REGARD,"neutral"),1);
        var read=repository.recall(character,1,Set.of());
        assertFalse(read.contains(old));
        assertTrue(read.stream().filter(e->e.topic().filter(ConversationRecollection.REGARD::equals).isPresent()).count()
                <=CharacterMemoryRepository.MOST_RELATIONS_RECALLED);
        assertTrue(read.size()<=CharacterMemoryRepository.most(1,0));
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(old,1));
        assertFalse(repository.recall(character,1,Set.of()).contains(old));
    }

    private ActorMemoryEntry entry(UUID with,String topic,String text) {
        var at=Instant.ofEpochSecond(++second);
        return new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,at),text,at,Optional.of(with),Optional.of(topic),false, java.util.Optional.empty());
    }
}
