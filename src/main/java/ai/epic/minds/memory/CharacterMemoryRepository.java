package ai.epic.minds.memory;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Blocking persistence boundary for committed summaries owned by character incarnation UUIDs.
 *
 * <p>Callers schedule every operation off Paper's server thread and validate actor binding and
 * evidence before admission. Character identity is independent of an entry's historical actor
 * UUID. Source receipts survive summary pruning, so exact retries remain idempotent after
 * retention and restart. Rebinding an actor does not erase another character's durable history.
 *
 * <p>What a character keeps is bounded by the one it is of, so that nobody's talk pushes out
 * another's: {@link #remember} keeps the newest entries of a kind for each counterpart, a player,
 * another resident or a name the character has only heard, and a character keeps entries of at
 * most {@link #PEOPLE} counterparts of a kind. {@link #recall} reads the newest of each kind and,
 * beside them, what is kept of the ones a talk is with or asks after.
 *
 * <p>The lifecycle owner initializes the additive schema, drains accepted operations, then
 * closes the repository. This contract performs no automatic legacy import, raw-dialogue
 * journaling, or live actor access. Recall is newest committed entry first, not occurrence-time
 * order. SQL failures are visible to the caller and must never become successful memory writes.
 */
public interface CharacterMemoryRepository extends AutoCloseable {
    /**
     * How many kinds a character's memories are bounded and read by: what was said to it, what a
     * player did to it, and what its own body lived through.
     */
    int KINDS = 3;
    /** Bounded completed-player facts added at central recall, independently of prose retention. */
    int MAX_DEALS_RECALLED = 128;
    /**
     * How many counterparts a character keeps entries of, for each of the two kinds that have
     * one. Past it the one whose newest entry is oldest is forgotten whole, name and all.
     */
    int PEOPLE = 64;
    /** Bounded newest player/resident relation values, one per counterpart and metadata kind. */
    int MOST_RELATIONS_RECALLED = 2 * PEOPLE;
    /** Latest hidden appointment per retained counterpart, for existing open-meeting limits/reminders. */
    int MOST_APPOINTMENTS_RECALLED = PEOPLE;
    /** Most counterparts, name keys among them, that one {@link #recall} may ask after. */
    int MAX_WITH = 16;
    /** Most names of one counterpart whose views {@link #recall} follows: the newest and two before it. */
    int NAMES_FOLLOWED = 3;
    /** Most counterparts one {@link #recall} reads because they go by a name that was asked after. */
    int NAMED_FOLLOWED = 3;

    /** Installs the schema or brings it to the current version, without changing legacy memory tables. */
    void initializeSchema() throws SQLException;

    /**
     * Atomically commits a source receipt and summary, then makes room among the entries of that
     * entry's kind. The kinds are bounded apart: what was said to the character, what a player did
     * to it, and what its own body lived through, so that none can push another out. An entry
     * with a counterpart makes room only among the entries of that same counterpart, of which the
     * newest 1..128 are retained, and beside those the newest name that counterpart gave and the
     * newest opinion, private acquaintance fold player/resident regard and agreed appointment, whatever their age. When the character then holds entries of more
     * than {@link #PEOPLE} counterparts of the kind, every entry of the one last heard of longest
     * ago is deleted. An entry with no counterpart makes room among the others that have none.
     * Identical source kind/time/summary is a duplicate even if actor attribution changed during
     * rebinding. The original receipt and retained entry remain unchanged on every retry.
     */
    MemoryWriteResult remember(ActorMemoryEntry entry, int retainedEntries) throws SQLException;

    /**
     * Returns an immutable snapshot of what one character brings to a talk, newest committed
     * first and each entry once:
     *
     * <ul>
     * <li>the newest 0..128 entries of each kind, whoever they are of;</li>
     * <li>the newest {@code limit} entries said by or of each counterpart in {@code with}, and as
     * many of what each of them did, however old;</li>
     * <li>the newest name each counterpart the character still keeps one for gave it, and for the
     * ones in {@code with} up to {@link #NAMES_FOLLOWED} different names;</li>
     * <li>the newest {@code limit} entries kept under {@link NameKey#id} of each of those names
     * of the ones in {@code with}: what the character has been told of whoever goes by them;</li>
     * <li>the newest private acquaintance fold of each explicit counterpart in {@code with},
     * even outside its ordinary prose window (the dialogue privacy owner still filters its use);</li>
     * <li>the newest opinion of each explicit counterpart, plus bounded newest hidden player/resident
     * relation metadata across retained counterparts for the relation-sync owner, plus latest hidden
     * appointments for existing open-meeting counts and time-gated reminders;</li>
     * <li>up to MAX_SETTLED newest unclosed accepted promises per explicit counterpart, independent
     * of prose pruning; existing settling source receipts close them without inventing an outcome;</li>
     * <li>and the same two reads for up to {@link #NAMED_FOLLOWED} other counterparts whose newest
     * name has its {@link NameKey#id} in {@code with}: whoever the character knows by a name that
     * was asked after, the most lately named first.</li>
     * </ul>
     *
     * A limit of zero returns nothing. At most {@link #most} entries are returned.
     *
     * @param with the ones the talk is with or asks after: a player, another resident's
     *     character, or the {@link NameKey#id} of a name, under which the views of whoever goes
     *     by it are kept; at most {@link #MAX_WITH}, and none for the newest of each kind and the
     *     names alone
     */
    List<ActorMemoryEntry> recall(UUID memoryIdentity, int limit, Set<UUID> with) throws SQLException;

    /** Atomically retains exact completed-player facts and a permanent opaque retry receipt. */
    MemoryWriteResult rememberDeal(PlayerDealRecord deal, int retainedEntries) throws SQLException;

    /**
     * Bounded positive NAME/met evidence for one incarnation, without names or memory text.
     * This NEVER certifies absent players unfamiliar; the lifecycle owner must separately certify coverage.
     * Empty Optional means positive evidence exceeded its bound or was invalid; absence is never certified here.
     */
    Optional<Set<UUID>> knownPlayerEvidence(UUID memoryIdentity) throws SQLException;

    /** Atomically records the first actual publication contact, idempotent by incarnation/player. */
    MemoryWriteResult rememberMeeting(PlayerMeeting meeting) throws SQLException;

    /**
     * The most entries {@link #recall} returns for this limit and this many counterparts asked
     * after: the kinds, what was said by and done by each one asked after and by each one read
     * for its name, what is kept under each name followed, a name for each of the people kept,
     * and the names followed.
     */
    static int most(int limit, int with) {
        return limit == 0 ? 0 : limit * (KINDS + with * (2 + NAMES_FOLLOWED) + 2 * NAMED_FOLLOWED) + PEOPLE
                + with * (1 + NAMES_FOLLOWED) + Math.min(MAX_DEALS_RECALLED, limit * (1 + with))
                + (3 + ConversationRecollection.MAX_SETTLED) * with + MOST_RELATIONS_RECALLED + MOST_APPOINTMENTS_RECALLED;
    }

    /** Closes owned connection resources once, after the caller has drained pending operations. */
    @Override
    void close() throws SQLException;
}
