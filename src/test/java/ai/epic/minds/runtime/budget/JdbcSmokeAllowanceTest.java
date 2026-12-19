package ai.epic.minds.runtime.budget;

import static org.junit.jupiter.api.Assertions.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real SQL reservation evidence; no provider or account data is stored. */
final class JdbcSmokeAllowanceTest {
    private JdbcDataSource data;
    private JdbcSmokeAllowance store;
    private final UUID run=UUID.randomUUID();
    @BeforeEach void setup() throws Exception {
        data=new JdbcDataSource();data.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSpendStore(data).initializeSchema();store=new JdbcSmokeAllowance(data);store.prepare(run);
    }
    @Test void oneReservationSurvivesRestartReprepareAndIdenticalTokenReplay() throws Exception {
        UUID token=UUID.randomUUID();assertTrue(store.reserve(run,token));assertFalse(store.reserve(run,token));
        store=new JdbcSmokeAllowance(data);store.prepare(run);assertFalse(store.reserve(run,UUID.randomUUID()));
    }
    @Test void concurrentConnectionsCanCommitOnlyOneDispatchPermission() throws Exception {
        var begin=new CountDownLatch(1);
        try(var tasks=Executors.newFixedThreadPool(2)) {
            var first=tasks.submit(()->{begin.await();return store.reserve(run,UUID.randomUUID());});
            var other=tasks.submit(()->{begin.await();return new JdbcSmokeAllowance(data).reserve(run,UUID.randomUUID());});
            begin.countDown();assertEquals(Set.of(true,false),Set.of(first.get(10,TimeUnit.SECONDS),other.get(10,TimeUnit.SECONDS)));
        }
    }
    @Test void missingRowsAndWriteFailuresFailClosedWithoutPretendingToReserve() throws Exception {
        assertThrows(SQLException.class,()->store.reserve(UUID.randomUUID(),UUID.randomUUID()));
        sql("ALTER TABLE epicai_minds_smoke_allowances ADD CONSTRAINT fixture_fail CHECK(reservations=0)");
        assertThrows(SQLException.class,()->store.reserve(run,UUID.randomUUID()));
        sql("ALTER TABLE epicai_minds_smoke_allowances DROP CONSTRAINT fixture_fail");assertTrue(store.reserve(run,UUID.randomUUID()));
    }
    @Test void operatorClearOfSelectionCannotReplenishTheOldRunAndNewRunIsExplicit() throws Exception {
        assertTrue(store.reserve(run,UUID.randomUUID()));
        // Clearing config selects no gate: it performs no DELETE/UPDATE on this irreversible history.
        new JdbcSpendStore(data).initializeSchema();store.prepare(run);assertFalse(store.reserve(run,UUID.randomUUID()));
        UUID next=UUID.randomUUID();store.prepare(next);assertTrue(store.reserve(next,UUID.randomUUID()));assertFalse(store.reserve(run,UUID.randomUUID()));
    }
    @Test void committedReservationWithLostAcknowledgementCannotDispatchOrBeReusedAfterRestart() throws Exception {
        var source=org.mockito.Mockito.mock(javax.sql.DataSource.class);
        org.mockito.Mockito.when(source.getConnection()).thenAnswer(invocation->{
            var actual=data.getConnection();
            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},
                    (proxy,method,args)->{
                        try {
                            Object result=method.invoke(actual,args);
                            if(method.getName().equals("commit"))throw new SQLException("fixture acknowledgement lost AFTER commit");
                            return result;
                        } catch(java.lang.reflect.InvocationTargetException wrapped){throw wrapped.getCause();}
                    });
        });
        var unknown=new JdbcSmokeAllowance(source);var sent=new java.util.concurrent.atomic.AtomicInteger();
        ai.epic.minds.llm.LanguageModel provider=value->{sent.incrementAndGet();return CompletableFuture.completedFuture(
                ai.epic.minds.llm.LanguageModelResult.completed(value,"answer"));};
        var request=new ai.epic.minds.llm.LanguageModelRequest(UUID.randomUUID(),UUID.randomUUID(),
                ai.epic.minds.llm.LanguageModelRequest.Intent.DIALOGUE,"private instruction","private context","private words",128);
        try(var gate=new ai.epic.minds.llm.SmokeAllowanceModel(provider,id->{
            try{return CompletableFuture.completedFuture(unknown.reserve(run,id));}
            catch(SQLException failure){return CompletableFuture.failedFuture(failure);}
        })) {
            assertEquals("smoke_allowance_unconfirmed",gate.generate(request).join().reason());assertEquals(0,sent.get());
        }
        store=new JdbcSmokeAllowance(data);store.prepare(run);
        assertFalse(store.reserve(run,request.requestId()));assertFalse(store.reserve(run,UUID.randomUUID()));
    }
    @Test void storageContainsOnlyOpaqueRunReservationIdsAndCountNeverPromptOrPlayerWords() throws Exception {
        store.reserve(run,UUID.randomUUID());var fields=new HashSet<String>();
        try(var c=data.getConnection();var columns=c.getMetaData().getColumns(null,null,"epicai_minds_smoke_allowances",null)) {
            while(columns.next())fields.add(columns.getString("COLUMN_NAME"));
        }
        assertEquals(Set.of("run_id","reservations","reservation_id"),fields);
    }

    private void sql(String command) throws SQLException {try(var c=data.getConnection();var s=c.createStatement()){s.execute(command);}}
}
