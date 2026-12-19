package ai.epic.minds.memory;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Ticket policy, not a world/actor registry or a replacement for durable unknown handling. */
final class AppointmentAuthorityTest {
    private static AppointmentStore.Pending value() {
        return new AppointmentStore.Pending(new AppointmentAgreement(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),
                UUID.randomUUID(),new ConversationRecollection.Meeting("home","noon"),Instant.EPOCH),0);
    }
    @Test void invalidatedTicketCannotExecuteAndExactFreshTicketExecutesOnlyOnce() {
        var authority=new AppointmentAuthority();var pending=value();var old=authority.capture(pending);var calls=new AtomicInteger();
        authority.invalidate(pending.agreement().characterId(),pending.agreement().playerId());
        assertFalse(authority.execute(old,pending,calls::incrementAndGet));authority.discard(old);
        var fresh=authority.capture(pending);assertTrue(authority.execute(fresh,pending,calls::incrementAndGet));
        assertFalse(authority.execute(fresh,pending,calls::incrementAndGet));assertEquals(1,calls.get());assertEquals(0,authority.outstandingKeys());
    }
    @Test void ticketCannotBeBorrowedForAnotherAttemptOrAnotherLifecycle() {
        var authority=new AppointmentAuthority();var pending=value();var lease=authority.capture(pending);
        assertFalse(authority.execute(lease,value(),()->fail("wrong attempt")));
        assertFalse(new AppointmentAuthority().execute(lease,pending,()->fail("wrong lifecycle")));
        assertTrue(authority.execute(lease,pending,()->{}));assertEquals(0,authority.outstandingKeys());
    }
    @Test void closeRevokesOutstandingOnlyAndDiscardDoesNotRevokeAnotherPersonsTicket() {
        var authority=new AppointmentAuthority();var first=value();var second=value();
        var a=authority.capture(first);var b=authority.capture(second);authority.discard(a);
        assertTrue(authority.execute(b,second,()->{}));var c=authority.capture(first);authority.revokeAll();
        assertFalse(authority.execute(c,first,()->fail("closed")));authority.discard(c);assertEquals(0,authority.outstandingKeys());
    }
}
