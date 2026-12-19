package ai.epic.minds.runtime.budget;

import java.sql.SQLException;
import java.util.List;

/**
 * Blocking persistence boundary for the running spend totals that make caps survive a restart.
 *
 * <p>{@link InferenceBudget} enforces caps from memory and only saves here, so a slow or failed
 * save never admits or refuses a request. Its caller runs every method off Paper's server thread:
 * the load during startup preparation, saves on the character-memory storage worker. One writer is
 * assumed. Failures propagate; a failed save leaves the stored totals behind the true ones, and the
 * budget keeps the unsaved amounts to save again.
 */
public interface SpendStore {
    /** Installs or verifies the spend schema without changing memory tables. */
    void initializeSchema() throws SQLException;

    /**
     * Returns the stored totals of the two current periods.
     *
     * @param dayStartEpochDay UTC epoch day of today
     * @param monthStartEpochDay UTC epoch day of the first of this month
     * @return every scope's row for that day and that month, in no particular order
     */
    List<SpendTotal> load(long dayStartEpochDay, long monthStartEpochDay) throws SQLException;

    /** Adds each increment to its scope and period row, creating the row when absent, in one transaction. */
    void add(List<SpendTotal> increments) throws SQLException;

    /**
     * Deletes rows of periods that started before the given day.
     *
     * @return how many rows were deleted
     */
    int prune(long beforeEpochDay) throws SQLException;
}
