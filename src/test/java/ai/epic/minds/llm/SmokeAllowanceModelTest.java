package ai.epic.minds.llm;

import static org.junit.jupiter.api.Assertions.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Controlled provider boundary: all intents are behind the same acknowledgement, including shutdown/unknown. */
final class SmokeAllowanceModelTest {
    private static LanguageModelRequest request(LanguageModelRequest.Intent intent) {
        return new LanguageModelRequest(UUID.randomUUID(),UUID.randomUUID(),intent,"private instruction","private context","private words",128);
    }
    @Test void everyIntentWaitsForDurableAckAndOnlyOneCanReachTheDelegate() {
        List<CompletableFuture<Boolean>> admissions=new ArrayList<>();List<LanguageModelRequest> sent=new ArrayList<>();
        try(var gate=new SmokeAllowanceModel(value->{sent.add(value);return CompletableFuture.completedFuture(LanguageModelResult.completed(value,"answer"));},
                id->{var result=new CompletableFuture<Boolean>();admissions.add(result);return result;})) {
            var requests=Arrays.stream(LanguageModelRequest.Intent.values()).map(SmokeAllowanceModelTest::request).toList();
            var results=requests.stream().map(gate::generate).toList();assertTrue(sent.isEmpty());
            admissions.getFirst().complete(true);
            for(int i=1;i<admissions.size();i++)admissions.get(i).complete(false);
            assertEquals(List.of(requests.getFirst()),sent);
            for(int i=1;i<results.size();i++) {
                assertEquals("smoke_allowance_exhausted",results.get(i).join().reason());
                assertEquals(ModelUsage.Billing.NONE,results.get(i).join().usage().billing());
                assertFalse(results.get(i).join().reason().contains("private"));
            }
        }
    }
    @Test void sqlUnknownNeverDispatchesEvenIfTheTransactionMayHaveCommitted() {
        List<LanguageModelRequest> sent=new ArrayList<>();
        try(var gate=new SmokeAllowanceModel(value->{sent.add(value);throw new AssertionError();},
                id->CompletableFuture.failedFuture(new SQLException("private database detail")))) {
            var result=gate.generate(request(LanguageModelRequest.Intent.DIALOGUE)).join();
            assertTrue(sent.isEmpty());assertEquals("smoke_allowance_unconfirmed",result.reason());assertEquals(ModelUsage.Billing.NONE,result.usage().billing());
        }
    }
    @Test void closeAndCancellationBeforeAckNeverStartProviderOrRefundAnything() {
        var admission=new CompletableFuture<Boolean>();List<LanguageModelRequest> sent=new ArrayList<>();
        var gate=new SmokeAllowanceModel(value->{sent.add(value);return new CompletableFuture<>();},id->admission);
        var result=gate.generate(request(LanguageModelRequest.Intent.DIALOGUE));gate.close();admission.complete(true);
        assertTrue(sent.isEmpty());assertEquals("model_closed",result.join().reason());
        var nextAdmission=new CompletableFuture<Boolean>();
        try(var next=new SmokeAllowanceModel(value->{sent.add(value);return new CompletableFuture<>();},id->nextAdmission)) {
            var cancelled=next.generate(request(LanguageModelRequest.Intent.PERSONA));cancelled.cancel(false);nextAdmission.complete(true);assertTrue(sent.isEmpty());
        }
    }
    @Test void delegateFailureConsumesTheOnlyPermissionAndDoesNotAutomaticallyRetry() {
        var permission=new java.util.concurrent.atomic.AtomicBoolean(true);List<LanguageModelRequest> sent=new ArrayList<>();
        try(var gate=new SmokeAllowanceModel(value->{sent.add(value);return CompletableFuture.failedFuture(new IllegalStateException("lost reply"));},
                id->CompletableFuture.completedFuture(permission.getAndSet(false)))) {
            var result=gate.generate(request(LanguageModelRequest.Intent.DIALOGUE)).join();
            assertEquals(ModelUsage.Billing.UNKNOWN,result.usage().billing());
            assertEquals("smoke_allowance_exhausted",gate.generate(request(LanguageModelRequest.Intent.CONVERSATION_MEMORY)).join().reason());
            assertEquals(1,sent.size());
        }
    }
    @Test void callerCancellationAfterDispatchDoesNotCancelTheAlreadyGivenProviderRequest() {
        var actual=new CompletableFuture<LanguageModelResult>();var value=request(LanguageModelRequest.Intent.DIALOGUE);
        try(var gate=new SmokeAllowanceModel(ignored->actual,id->CompletableFuture.completedFuture(true))) {
            var reply=gate.generate(value);reply.cancel(false);assertFalse(actual.isCancelled());
            actual.complete(LanguageModelResult.completed(value,"done"));assertTrue(reply.isCancelled());
        }
    }
}
