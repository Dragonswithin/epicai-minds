package ai.epic.minds.memory;

/**
 * Outcome of committing one character memory source through the asynchronous runtime boundary.
 *
 * <p>A repository returns accepted, duplicate, or conflicting source evidence. Only the binding
 * owner returns {@link #STALE_BINDING}; a database does not infer a current Core actor binding.
 */
public enum MemoryWriteResult {
    ACCEPTED,
    DUPLICATE,
    SOURCE_CONFLICT,
    STALE_BINDING
}
