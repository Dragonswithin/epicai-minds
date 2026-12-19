package ai.epic.minds.memory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded, process-local leases associating Core actor slots with durable character identities.
 *
 * <p>Each actor and character has at most one current binding. Binding the same character to
 * another Core actor explicitly transfers its association and invalidates the previous token;
 * reusing an actor slot for another character also invalidates its old token. Tokens use object
 * identity and cannot be revived across close, unbind, or a different registry instance.
 *
 * <p>This owner stores no memories and performs no I/O or Core calls. Durable memory remains
 * keyed by character UUID in {@link CharacterMemoryRepository}; changing these associations
 * never deletes that character's rows. Callers must establish character identity independently
 * of a potentially reused Core actor UUID. Synchronized operations touch bounded maps only.
 */
public final class ActorMemoryBindings implements AutoCloseable {
    private final int maxActors;
    private final Map<UUID, Binding> byActor = new HashMap<>();
    private final Map<UUID, Binding> byCharacter = new HashMap<>();
    private boolean closed;

    public ActorMemoryBindings(int maxActors) {
        if (maxActors < 1) {
            throw new IllegalArgumentException("Actor binding limit must be positive.");
        }
        this.maxActors = maxActors;
    }

    /** Admits or transfers one character association without accessing or deleting stored memory. */
    public synchronized Binding bind(UUID actorId, UUID memoryIdentity) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(memoryIdentity, "memoryIdentity");
        if (closed) {
            throw new IllegalStateException("Actor memory bindings are closed.");
        }
        Binding priorActor = byActor.get(actorId);
        Binding priorCharacter = byCharacter.get(memoryIdentity);
        int resultingActors = byActor.size() + (priorActor == null ? 1 : 0)
                - (priorCharacter != null && priorCharacter != priorActor ? 1 : 0);
        if (resultingActors > maxActors) {
            throw new IllegalStateException("Actor memory binding capacity is exhausted.");
        }
        remove(priorActor);
        remove(priorCharacter);
        Binding binding = new Binding(actorId, memoryIdentity);
        byActor.put(actorId, binding);
        byCharacter.put(memoryIdentity, binding);
        return binding;
    }

    /** Invalidates only this exact token; a stale callback cannot release a replacement. */
    public synchronized boolean unbind(Binding binding) {
        if (!isCurrent(binding)) {
            return false;
        }
        remove(binding);
        return true;
    }

    public synchronized boolean isCurrent(Binding binding) {
        Objects.requireNonNull(binding, "binding");
        return !closed && byActor.get(binding.actorId) == binding;
    }

    public synchronized int actorCount() {
        return byActor.size();
    }

    /** Invalidates all process-local leases; character rows are owned by the repository. */
    @Override
    public synchronized void close() {
        closed = true;
        byActor.clear();
        byCharacter.clear();
    }

    private void remove(Binding binding) {
        if (binding != null) {
            byActor.remove(binding.actorId, binding);
            byCharacter.remove(binding.memoryIdentity, binding);
        }
    }

    /** Opaque association token, created only by its registry, with identity-based equality. */
    public static final class Binding {
        private final UUID actorId;
        private final UUID memoryIdentity;

        private Binding(UUID actorId, UUID memoryIdentity) {
            this.actorId = actorId;
            this.memoryIdentity = memoryIdentity;
        }

        public UUID actorId() {
            return actorId;
        }

        public UUID memoryIdentity() {
            return memoryIdentity;
        }
    }
}
