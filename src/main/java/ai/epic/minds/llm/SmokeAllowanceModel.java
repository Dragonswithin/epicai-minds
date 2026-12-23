package ai.epic.minds.llm;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Optional smoke-only asynchronous durable admission, shared by every intent before the ordinary provider.
 * The reservation is never refunded, even if dispatch later fails or never starts. SQL acknowledgement
 * uncertainty permits no dispatch. No prompt, character or player data enters allowance storage/logs.
 */
public final class SmokeAllowanceModel implements LanguageModel {
    private static final int MAX_PENDING=128;
    private final LanguageModel delegate;
    private final Function<UUID,CompletableFuture<Boolean>> reserve;
    private final Set<Pending> pending=new HashSet<>();
    private boolean closed;
    private static final class Pending {
        final LanguageModelRequest request;
        final CompletableFuture<LanguageModelResult> result=new CompletableFuture<>();
        boolean dispatched;
        Pending(LanguageModelRequest request){this.request=request;}
    }
    public SmokeAllowanceModel(LanguageModel delegate,Function<UUID,CompletableFuture<Boolean>> reserve) {
        this.delegate=Objects.requireNonNull(delegate);this.reserve=Objects.requireNonNull(reserve);
    }
    @Override public CompletableFuture<LanguageModelResult> generate(LanguageModelRequest request) {
        Objects.requireNonNull(request);Pending value=new Pending(request);
        synchronized(this) {
            if(closed)return unavailable(request,"model_closed");
            if(pending.size()>=MAX_PENDING)return unavailable(request,"smoke_allowance_busy");
            pending.add(value);
        }
        value.result.whenComplete((ignored,failure)->{synchronized(this){if(!value.dispatched)pending.remove(value);}});
        try {
            Objects.requireNonNull(reserve.apply(request.requestId())).whenComplete((allowed,failure)->{
                CompletableFuture<LanguageModelResult> actual;
                synchronized(this) {
                    if(closed || value.result.isDone()) {pending.remove(value);return;}
                    if(failure!=null || !Boolean.TRUE.equals(allowed)) {
                        pending.remove(value);
                        value.result.complete(LanguageModelResult.unavailable(request,
                                failure==null?"smoke_allowance_exhausted":"smoke_allowance_unconfirmed"));return;
                    }
                    // Keep close atomic with the one dispatch decision; the provider itself returns immediately.
                    value.dispatched=true;
                    try {actual=Objects.requireNonNull(delegate.generate(request));}
                    catch(RuntimeException unknown) {actual=CompletableFuture.failedFuture(unknown);}
                }
                actual.whenComplete((result,error)->{
                    synchronized(this){pending.remove(value);}
                    value.result.complete(error==null && result!=null?result:LanguageModelResult.unavailable(request,
                            "model_transport_failed").withUsage(ModelUsage.unknown()));
                });
            });
        } catch(RuntimeException unavailable) {
            synchronized(this){pending.remove(value);}
            value.result.complete(LanguageModelResult.unavailable(request,"smoke_allowance_unconfirmed"));
        }
        return value.result;
    }
    /** The wrapped provider's own states; a request the allowance refuses never reaches it and is not in them. */
    @Override public List<LanguageModelState> states() {return delegate.states();}
    private static CompletableFuture<LanguageModelResult> unavailable(LanguageModelRequest request,String code) {
        return CompletableFuture.completedFuture(LanguageModelResult.unavailable(request,code));
    }
    @Override public void close() {
        List<Pending> stopped;
        synchronized(this) {
            if(closed)return;closed=true;stopped=List.copyOf(pending);pending.clear();
        }
        try {delegate.close();}
        finally {
            for(Pending value:stopped)value.result.complete(LanguageModelResult.unavailable(value.request,"model_closed")
                    .withUsage(value.dispatched?ModelUsage.unknown():ModelUsage.NONE));
        }
    }
}
