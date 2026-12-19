package ai.epic.minds.memory;

import java.util.*;

/**
 * Process-local revocation of acknowledged durable attempts while dispatch crosses threads.
 * No JDBC or world read belongs here. Only outstanding tickets are retained; this is not a
 * second resident/profile registry. Superseding writers invalidate BEFORE changing SQL, and
 * the server holds this short lock only for its existing nonblocking owner submit call.
 */
public final class AppointmentAuthority {
    private record Key(UUID character,UUID player) { }
    private static final class Cell {int references;boolean revoked;}
    public static final class Lease {
        private final AppointmentAuthority owner;
        private final AppointmentStore.Pending expected;
        private final Cell cell;
        private boolean spent;
        private Lease(AppointmentAuthority owner,AppointmentStore.Pending expected,Cell cell) {
            this.owner=owner;this.expected=expected;this.cell=cell;
        }
    }
    private final Map<Key,Cell> outstanding=new HashMap<>();
    /** Capture before the SQL claim. Only an acknowledged successful claim may expose this ticket to dispatch. */
    synchronized Lease capture(AppointmentStore.Pending expected) {
        Objects.requireNonNull(expected);Cell cell=outstanding.computeIfAbsent(key(expected),ignored->new Cell());
        cell.references++;return new Lease(this,expected,cell);
    }
    public synchronized void invalidate(UUID character,UUID player) {
        Cell cell=outstanding.remove(new Key(character,player));if(cell!=null)cell.revoked=true;
    }
    /** Atomically validate/consume exact authority and make the existing one owner call, server thread only. */
    public synchronized boolean execute(Lease lease,AppointmentStore.Pending expected,Runnable submit) {
        Objects.requireNonNull(submit);
        if(lease==null || lease.owner!=this || lease.spent || !lease.expected.equals(expected)
                || lease.cell.revoked || outstanding.get(key(expected))!=lease.cell)return false;
        discard(lease);submit.run();return true;
    }
    /** Release process resources, never a durable SQL attempt or physical request. */
    public synchronized void discard(Lease lease) {
        if(lease==null || lease.owner!=this || lease.spent)return;
        lease.spent=true;lease.cell.references--;
        if(lease.cell.references==0)outstanding.remove(key(lease.expected),lease.cell);
    }
    public synchronized void revokeAll() {
        outstanding.values().forEach(cell->cell.revoked=true);outstanding.clear();
    }
    synchronized int outstandingKeys(){return outstanding.size();}
    private static Key key(AppointmentStore.Pending value) {
        return new Key(value.agreement().characterId(),value.agreement().playerId());
    }
}
