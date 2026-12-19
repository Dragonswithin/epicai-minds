package ai.epic.minds.memory;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Blocking persistence boundary for the one {@link PersonaSheet} a character keeps for life.
 *
 * <p>Its caller runs every method off Paper's server thread: schema installation during startup
 * preparation, reads and writes on the character-memory storage worker. A sheet is written once:
 * {@link #save} never replaces one, so two writers racing for the same character leave the first
 * sheet standing and the character does not change. Failures propagate; a stored row that is not a
 * valid sheet is a failure, never an absent sheet, so it is not silently written over.
 */
public interface PersonaStore {
    /** Installs or verifies the character sheet schema without changing other tables. */
    void initializeSchema() throws SQLException;

    /** The character's sheet, or empty when none has been written. */
    Optional<PersonaSheet> load(UUID characterId) throws SQLException;

    /**
     * The most recently written sheets, newest first, at most {@code limit} of them, for reading
     * into memory at start. A stored row that is not a valid sheet is left out here, so that the
     * character's own {@link #load} reports it as the failure it is.
     */
    Map<UUID, PersonaSheet> newest(int limit) throws SQLException;

    /**
     * Stores a character's sheet unless it already has one.
     *
     * @param model the provider's name for the model that wrote it, for the record
     * @param writtenAt when it was written
     * @return true when stored; false when the character already had a sheet, which is kept
     */
    boolean save(UUID characterId, PersonaSheet sheet, String model, Instant writtenAt) throws SQLException;
}
