package ai.epic.minds.memory;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Minds-owned long-term village facts. Blocking calls belong only on the existing storage worker. */
public interface VillageHistoryStore {
    /** Explicit disposition for missing historical publications, never invented event payloads. */
    enum Gap { PRIOR_HISTORY_UNKNOWN, WRITER_SESSION_UNCONFIRMED, APPEND_UNCONFIRMED, RETENTION_OR_WORLD_RESET }

    /** Atomically retain this confirmed page and its historical-loss disposition; no source cursor is advanced. */
    void archive(UUID sourceId, long through, List<VillageHistoryEvent> events, Set<Gap> gaps) throws SQLException;

    /** Bounded oldest unprojected facts, including UNKNOWN projections which must pause in order. */
    List<VillageHistoryEvent> pending(int limit) throws SQLException;

    /** Called only after every intended character memory is ACCEPTED or DUPLICATE. */
    void projected(VillageHistoryEvent event) throws SQLException;

    /** Exact confirmed history for one world/village, newest publication first; not an automatic prompt feed. */
    List<VillageHistoryEvent> history(UUID worldId, String villageKey, int limit) throws SQLException;
}
