package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Actual SQL intent admission/restart controls; no server, movement or provider. */
final class JdbcAppointmentStoreTest {
    private final UUID character=UUID.randomUUID(),actor=UUID.randomUUID(),player=UUID.randomUUID();
    private final Instant now=Instant.parse("2026-11-17T16:00:00Z");
    private JdbcDataSource data;
    private JdbcCharacterMemoryRepository repository;
    private JdbcAppointmentStore store;
    @BeforeEach void setup() throws Exception {
        data=new JdbcDataSource();data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        repository=new JdbcCharacterMemoryRepository(data,()->{});repository.initializeSchema();store=new JdbcAppointmentStore(data,repository.appointmentAuthority());
    }
    @Test void exactAcceptedAgreementAndIntentCommitTogetherSurviveProsePruningAndReopen() throws Exception {
        var memory=agreement(0);repository.remember(memory,1);
        repository.remember(new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,now),"Another conversation.",now,
                Optional.of(player),Optional.of("other"),false,Optional.empty()),1);
        var reopened=new JdbcAppointmentStore(data,repository.appointmentAuthority());reopened.recover();
        var pending=reopened.pending(now,8, 0);assertEquals(1,pending.size());
        assertEquals(AppointmentAgreement.from(memory).orElseThrow(),pending.getFirst().agreement());
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(memory,1));
        assertEquals(1,reopened.pending(now,8, 0).size());
        assertTrue(reopened.pending(now.plus(AppointmentAgreement.OPEN_FOR),8, 0).isEmpty());
    }
    @Test void failedIntentInsertRollsBackSummaryReceiptAndSupersedingThenSameSourceRetries() throws Exception {
        repository.remember(agreement(0),1);
        sql("ALTER TABLE epicai_minds_appointments ADD CONSTRAINT fixture_fail CHECK(commit_order<2)");
        var later=agreement(1);assertThrows(SQLException.class,()->repository.remember(later,1));
        assertEquals(1,count("epicai_minds_character_memory_receipts"));
        assertEquals(1,store.pending(now,8, 0).size());
        sql("ALTER TABLE epicai_minds_appointments DROP CONSTRAINT fixture_fail");
        assertEquals(MemoryWriteResult.ACCEPTED,repository.remember(later,1));
        assertEquals(later.source().sourceId(),store.pending(now,8, 0).getFirst().agreement().sourceId());
    }
    @Test void interruptedOrLostSubmissionNeverReappearsAsUnsubmittedOnRestart() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8, 0).getFirst();
        assertTrue(store.begin(pending).isPresent());assertTrue(store.begin(pending).isEmpty());assertTrue(store.pending(now,8, 0).isEmpty());
        store=new JdbcAppointmentStore(data,repository.appointmentAuthority());store.recover();
        assertTrue(store.pending(now,8, 0).isEmpty());assertEquals("REVIEW",state());
        assertTrue(store.begin(pending).isEmpty());
        assertThrows(SQLException.class,()->store.resolve(pending,AppointmentStore.State.PENDING,Optional.empty()));
    }
    @Test void onlyKnownRefusalsRetryAndThreeAttemptsExhaustWithoutInventingSuccess() throws Exception {
        repository.remember(agreement(0),1);
        for(int i=0;i<3;i++) {
            var pending=store.pending(now,8, 0).getFirst();assertEquals(i,pending.attempts());assertTrue(store.begin(pending).isPresent());
            store.resolve(pending,AppointmentStore.State.PENDING,Optional.empty());
        }
        assertTrue(store.pending(now,8, 0).isEmpty());assertEquals("EXHAUSTED",state());
    }
    @Test void knownAcceptedRequestAndUnknownReplyAreTerminalForAutomaticAdmission() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8, 0).getFirst();assertTrue(store.begin(pending).isPresent());
        UUID request=UUID.randomUUID();store.resolve(pending,AppointmentStore.State.ACCEPTED,Optional.of(request));
        store.recover();assertTrue(store.pending(now,8, 0).isEmpty());assertEquals("ACCEPTED",state());
        repository.remember(agreement(1),1);var later=store.pending(now,8, 0).getFirst();assertTrue(store.begin(later).isPresent());
        store.resolve(later,AppointmentStore.State.REVIEW,Optional.empty());assertTrue(store.pending(now,8, 0).isEmpty());
        assertThrows(IllegalArgumentException.class,()->store.resolve(later,AppointmentStore.State.ACCEPTED,Optional.empty()));
    }
    @Test void forgedActorPlayerOrPlaceCannotClaimAnotherExactAgreement() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8, 0).getFirst();var a=pending.agreement();
        var forged=new AppointmentAgreement(a.sourceId(),UUID.randomUUID(),a.characterId(),a.playerId(),a.meeting(),a.at());
        assertTrue(store.begin(new AppointmentStore.Pending(forged,0)).isEmpty());
        forged=new AppointmentAgreement(a.sourceId(),a.actorId(),a.characterId(),UUID.randomUUID(),a.meeting(),a.at());
        assertTrue(store.begin(new AppointmentStore.Pending(forged,0)).isEmpty());
        forged=new AppointmentAgreement(a.sourceId(),a.actorId(),a.characterId(),a.playerId(),new ConversationRecollection.Meeting("well","noon"),a.at());
        assertTrue(store.begin(new AppointmentStore.Pending(forged,0)).isEmpty());assertTrue(store.begin(pending).isPresent());
    }
    @Test void rememberedLegacyMeetingDoesNotCertifyAnUnsubmittedIntent() throws Exception {
        repository.remember(agreement(0),1);sql("DELETE FROM epicai_minds_appointments");repository.initializeSchema();
        assertTrue(store.pending(now,8, 0).isEmpty());
        assertEquals(1,count("epicai_minds_character_memories"));
    }
    @Test void unusedReservationCanReleaseButNeverEraseAnAcceptedOutcome() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8, 0).getFirst();assertTrue(store.begin(pending).isPresent());
        store.release(pending);assertEquals(pending,store.pending(now,8, 0).getFirst());assertTrue(store.begin(pending).isPresent());
        store.resolve(pending,AppointmentStore.State.ACCEPTED,Optional.of(UUID.randomUUID()));
        assertThrows(SQLException.class,()->store.release(pending));assertTrue(store.pending(now,8, 0).isEmpty());
    }
    @Test void wholePersonForgettingSupersedesUnsubmittedAppointmentInsteadOfResurrectingARequest() throws Exception {
        var memory=agreement(0);repository.remember(memory,1);
        for(int i=1;i<=64;i++)repository.remember(new ActorMemoryEntry(actor,character,
                new ActorMemorySource(UUID.randomUUID(),ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,now),
                "Another traveller spoke.",now,Optional.of(UUID.randomUUID()),Optional.of("talk"),false,Optional.empty()),1);
        assertTrue(store.pending(now,8, 0).isEmpty());assertEquals("SUPERSEDED",state());
        assertEquals(MemoryWriteResult.DUPLICATE,repository.remember(memory,1));assertTrue(store.pending(now,8, 0).isEmpty());
    }

    @Test void pendingPagesHaveStableIdentityOrderingAndDoNotRepeatEarlierRows() throws Exception {
        for(int i=0;i<3;i++) {
            var value=agreement(0);
            repository.remember(new ActorMemoryEntry(value.actorId(),value.memoryIdentity(),value.source(),value.summary(),
                    value.committedAt(),Optional.of(UUID.randomUUID()),value.topic(),false,Optional.empty()),1);
        }
        var first=store.pending(now,2,0);var next=store.pending(now,2,2);
        assertEquals(2,first.size());assertEquals(1,next.size());
        assertTrue(first.stream().noneMatch(value->value.agreement().sourceId().equals(next.getFirst().agreement().sourceId())));
    }

    @Test void agreedMeetingRemainsInCentralRecallWhenOrdinaryProseAndGlobalPagesMoveOn() throws Exception {
        var meeting=agreement(0);repository.remember(meeting,1);
        for(int i=0;i<8;i++)repository.remember(new ActorMemoryEntry(actor,character,
                new ActorMemorySource(UUID.randomUUID(),ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,now),
                "Later private talk.",now,Optional.of(player),Optional.of("other"),true,Optional.empty()),1);
        assertTrue(repository.recall(character,1,Set.of(player)).contains(meeting),"private appointment survives its prose window");
        assertTrue(repository.recall(character,1,Set.of()).contains(meeting),"whole open-meeting count cannot depend on prose rank");
    }

    @Test void supersedingAfterTheOwnerCallKeepsItsActualAcceptedReceiptWithoutRevivingOldWork() throws Exception {
        var old=agreement(0);repository.remember(old,1);var pending=store.pending(now,8,0).getFirst();
        var lease=store.begin(pending).orElseThrow();UUID request=UUID.randomUUID();
        assertTrue(repository.appointmentAuthority().execute(lease,pending,()->{}));
        var newer=agreement(1);repository.remember(newer,1);
        store.resolve(pending,AppointmentStore.State.ACCEPTED,Optional.of(request));
        try(var c=data.getConnection();var query=c.prepareStatement("SELECT state,request_id FROM epicai_minds_appointments WHERE source_id=?")) {
            query.setObject(1,old.source().sourceId());try(var rows=query.executeQuery()) {
                assertTrue(rows.next());assertEquals("ACCEPTED",rows.getString(1));assertEquals(request,rows.getObject(2,UUID.class));
            }
        }
        assertEquals(List.of(newer.source().sourceId()),store.pending(now,8,0).stream().map(value->value.agreement().sourceId()).toList());
    }
    @Test void supersedingAfterAnActualRefusalNeverRestoresTheOlderPendingAgreement() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8,0).getFirst();
        var lease=store.begin(pending).orElseThrow();assertTrue(repository.appointmentAuthority().execute(lease,pending,()->{}));
        var newer=agreement(1);repository.remember(newer,1);
        store.resolve(pending,AppointmentStore.State.PENDING,Optional.empty());
        assertEquals(List.of(newer.source().sourceId()),store.pending(now,8,0).stream().map(value->value.agreement().sourceId()).toList());
    }

    @Test void failedSupersedingTransactionStillRevokesStaleTicketButAllowsAFreshKnownUnsubmittedAttempt() throws Exception {
        repository.remember(agreement(0),1);var pending=store.pending(now,8,0).getFirst();var old=store.begin(pending).orElseThrow();
        sql("ALTER TABLE epicai_minds_appointments ADD CONSTRAINT fixture_fail CHECK(commit_order<2)");
        assertThrows(SQLException.class,()->repository.remember(agreement(1),1));
        assertFalse(repository.appointmentAuthority().execute(old,pending,()->fail("stale ticket")));
        repository.appointmentAuthority().discard(old);store.release(pending);
        assertEquals(pending,store.pending(now,8,0).getFirst());
        var fresh=store.begin(pending).orElseThrow();assertTrue(repository.appointmentAuthority().execute(fresh,pending,()->{}));
        store.resolve(pending,AppointmentStore.State.ACCEPTED,Optional.of(UUID.randomUUID()));
        assertEquals(0,repository.appointmentAuthority().outstandingKeys());
    }

    private ActorMemoryEntry agreement(int second) {
        var at=now.plusSeconds(second);
        return new ActorMemoryEntry(actor,character,new ActorMemorySource(UUID.randomUUID(),
                ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY,at),AppointmentAgreement.line(new ConversationRecollection.Meeting("home","noon")),
                at,Optional.of(player),Optional.of(AppointmentAgreement.TOPIC),false,Optional.empty());
    }
    private String state() throws SQLException {try(var c=data.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT state FROM epicai_minds_appointments ORDER BY commit_order DESC LIMIT 1")){assertTrue(r.next());return r.getString(1);}}
    private void sql(String text) throws SQLException {try(var c=data.getConnection();var s=c.createStatement()){s.execute(text);}}
    private long count(String table) throws SQLException {try(var c=data.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM "+table)){assertTrue(r.next());return r.getLong(1);}}
}
