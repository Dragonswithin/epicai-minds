package ai.epic.minds.runtime.dialogue;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

final class RecognitionHandoffTest {
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final ArrayDeque<Runnable> callbacks = new ArrayDeque<>();
    private final Owner owner = new Owner();
    private CompletableFuture<Optional<Set<UUID>>> read = CompletableFuture.completedFuture(Optional.of(Set.of()));
    private final ResidentRelationsSync sync = new ResidentRelationsSync(() -> Optional.of(owner),
            ignored -> CompletableFuture.completedFuture(List.of()), (ignored, created) -> read,
            callbacks::add, ignored -> { });

    @Test
    void completeEmptyIsDistinctFromUnknownAndFailedReadWithdrawsOldCertificate() {
        sync.sync(); drain();
        assertEquals(Optional.of(Set.of()), owner.players);
        read = CompletableFuture.failedFuture(new IllegalStateException("storage unavailable"));
        sync.sync(); drain();
        assertEquals(Optional.empty(), owner.players);
    }

    @Test
    void newPublicationWithdrawsBeforeStorageReplyAndLateReadCannotRestoreStaleAbsence() {
        sync.sync(); drain();
        assertEquals(Optional.of(Set.of()), owner.players);
        read = new CompletableFuture<>();
        sync.sync();
        sync.meetingChanged(character);
        assertEquals(Optional.empty(), owner.players);
        assertEquals(1, owner.withdrawals);
        read.complete(Optional.of(Set.of()));
        drain();
        assertEquals(Optional.empty(), owner.players, "old complete-empty result must not survive new publication");
        read = CompletableFuture.completedFuture(Optional.of(Set.of(player)));
        sync.sync(); drain();
        assertEquals(Optional.of(Set.of(player)), owner.players);
    }

    @Test
    void missingCurrentIncarnationMetadataNeverCallsStorageOrClaimsComplete() {
        owner.created = Optional.empty();
        read = CompletableFuture.completedFuture(Optional.of(Set.of(player)));
        sync.sync(); drain();
        assertEquals(Optional.empty(), owner.players);
        owner.present = false;
        sync.meetingChanged(character);
        assertEquals(0, owner.withdrawals, "removed incarnation is not handed to another identity");
    }

    private void drain() { while (!callbacks.isEmpty()) callbacks.remove().run(); }

    private final class Owner implements ResidentRelationsPort {
        Optional<Set<UUID>> players = Optional.empty();
        Optional<Instant> created = Optional.of(Instant.EPOCH);
        int withdrawals;
        boolean present = true;
        public List<UUID> residents() { return present ? List.of(character) : List.of(); }
        public Optional<Instant> createdAt(UUID id) { return created; }
        public String unknownMeetings(UUID id) { players = Optional.empty(); withdrawals++; return SET; }
        public String hand(UUID id, List<UUID> friends, List<ResidentRelations.Pastime> pastimes,
                           Standing standing, Optional<Set<UUID>> met) { players = met; return SET; }
    }
}
