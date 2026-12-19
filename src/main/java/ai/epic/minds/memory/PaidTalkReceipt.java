package ai.epic.minds.memory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** The existing private buyer receipt identity and payload; never a model memory or consent token. */
public final class PaidTalkReceipt {
    public static final String TOPIC = "paid_talk";
    private PaidTalkReceipt() { }

    /** Identity formula is unchanged so every previously recorded buyer receipt remains valid. */
    public static ActorMemorySource source(UUID character, UUID buyer, UUID about, Instant when) {
        Objects.requireNonNull(character); Objects.requireNonNull(buyer); Objects.requireNonNull(about); Objects.requireNonNull(when);
        UUID id = UUID.nameUUIDFromBytes(("epicai-minds/paid-talk/" + character + "/" + buyer + "/" + about + "/"
                + when.getEpochSecond() + "." + when.getNano()).getBytes(StandardCharsets.UTF_8));
        return new ActorMemorySource(id, ActorMemorySource.Kind.PUBLISHED_DIALOGUE_SUMMARY, when);
    }

    public static boolean isAbout(ActorMemoryEntry receipt, UUID about) {
        return receipt.topic().filter(TOPIC::equals).isPresent() && receipt.counterpart().isPresent()
                && receipt.source().sourceId().equals(source(receipt.memoryIdentity(), receipt.counterpart().orElseThrow(),
                about, receipt.source().occurredAt()).sourceId());
    }

    public static ActorMemoryEntry entry(UUID actor, UUID character, UUID buyer, UUID about, String givenName, Instant when) {
        return new ActorMemoryEntry(actor, character, source(character, buyer, about, when), givenName, when,
                Optional.of(buyer), Optional.of(TOPIC), false, Optional.empty());
    }
}
