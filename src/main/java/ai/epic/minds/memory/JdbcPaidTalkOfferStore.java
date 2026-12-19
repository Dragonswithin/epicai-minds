package ai.epic.minds.memory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Storage-worker-only private paid-information correlation; no method submits an owner action or transfers items. */
public final class JdbcPaidTalkOfferStore implements PaidTalkOfferStore {
    private static final String TABLE = "epicai_minds_paid_talk_offers";
    private final DataSource data;

    public JdbcPaidTalkOfferStore(DataSource data) { this.data = Objects.requireNonNull(data); }

    @Override public Prepared prepare(Offer offer) throws SQLException {
        Objects.requireNonNull(offer);
        return JdbcTransactions.run(data, connection -> {
            Optional<Pending> existing = read(connection, offer.offerId(), true);
            if (existing.isPresent()) { return existing.orElseThrow().offer().equals(offer) ? Prepared.DUPLICATE : Prepared.CONFLICT; }
            if (unresolved(connection, offer.characterId(), offer.buyerId(), offer.aboutId()) || alreadyBought(connection, offer)) { return Prepared.BLOCKED; }
            // The unique pending-subject constraint also protects two concurrent first inserts.
            try (var insert = connection.prepareStatement("INSERT INTO " + TABLE + " (offer_id,actor_id,memory_identity,"
                    + "body_id,buyer_id,about_id,given_name,emeralds,offered_second,offered_nano,expires_second,expires_nano,"
                    + "phase,pending_subject) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'PREPARED',?)")) {
                insert.setObject(1, offer.offerId()); insert.setObject(2, offer.actorId());
                insert.setObject(3, offer.characterId()); insert.setObject(4, offer.bodyId());
                insert.setObject(5, offer.buyerId()); insert.setObject(6, offer.aboutId());
                insert.setString(7, offer.givenName()); insert.setInt(8, offer.emeralds());
                insert.setLong(9, offer.offeredAt().getEpochSecond()); insert.setInt(10, offer.offeredAt().getNano());
                insert.setLong(11, offer.expiresAt().getEpochSecond()); insert.setInt(12, offer.expiresAt().getNano());
                insert.setObject(13, offer.aboutId()); insert.executeUpdate();
            }
            return Prepared.STORED;
        });
    }

    @Override public boolean begin(Offer exact) throws SQLException {
        return JdbcTransactions.run(data, connection -> {
            var row = read(connection, exact.offerId(), true);
            if (row.isEmpty() || !row.orElseThrow().offer().equals(exact) || row.orElseThrow().phase() != Phase.PREPARED) { return false; }
            update(connection, exact, Phase.SUBMITTING, Optional.empty(), Optional.empty());
            return true;
        });
    }

    @Override public void bindRequest(Offer exact, UUID requestId) throws SQLException {
        Objects.requireNonNull(requestId);
        JdbcTransactions.run(data, connection -> {
            Pending row = require(connection, exact);
            if (row.requestId().isPresent()) {
                if (!row.requestId().orElseThrow().equals(requestId)) { throw conflict(); }
                return null;
            }
            if (row.phase() != Phase.SUBMITTING && row.phase() != Phase.REVIEW) { throw conflict(); }
            update(connection, exact, Phase.REQUESTED, Optional.of(requestId), Optional.empty());
            return null;
        });
    }

    @Override public void noTransfer(Offer exact) throws SQLException {
        JdbcTransactions.run(data, connection -> {
            Pending row = require(connection, exact);
            if (row.phase() == Phase.NO_TRANSFER) { return null; }
            if (row.requestId().isPresent() || row.completedAt().isPresent()
                    || row.phase() != Phase.PREPARED && row.phase() != Phase.SUBMITTING && row.phase() != Phase.REVIEW) {
                throw conflict();
            }
            update(connection, exact, Phase.NO_TRANSFER, Optional.empty(), Optional.empty());
            return null;
        });
    }

    @Override public void review(Offer exact) throws SQLException {
        JdbcTransactions.run(data, connection -> {
            Pending row = require(connection, exact);
            if (row.phase() != Phase.ACKNOWLEDGED && row.phase() != Phase.NO_TRANSFER) {
                update(connection, exact, Phase.REVIEW, row.requestId(), row.completedAt());
            }
            return null;
        });
    }

    @Override public Pending completed(Offer exact, UUID requestId, Instant observedAt) throws SQLException {
        Objects.requireNonNull(requestId); Objects.requireNonNull(observedAt);
        return JdbcTransactions.run(data, connection -> {
            Pending row = require(connection, exact);
            if (!row.requestId().equals(Optional.of(requestId))) { throw conflict(); }
            if (row.completedAt().isPresent()) { return row; } // Never generate another receipt time on replay.
            if (row.phase() != Phase.REQUESTED && row.phase() != Phase.REVIEW) { throw conflict(); }
            if (observedAt.isBefore(exact.offeredAt())) { throw conflict(); }
            update(connection, exact, Phase.RECEIPT_DUE, row.requestId(), Optional.of(observedAt));
            return new Pending(exact, Phase.RECEIPT_DUE, row.requestId(), Optional.of(observedAt));
        });
    }

    @Override public void acknowledge(Offer exact, UUID requestId, Instant completedAt) throws SQLException {
        JdbcTransactions.run(data, connection -> {
            Pending row = require(connection, exact);
            if (!row.requestId().equals(Optional.of(requestId)) || !row.completedAt().equals(Optional.of(completedAt))
                    || row.phase() != Phase.RECEIPT_DUE && row.phase() != Phase.ACKNOWLEDGED) { throw conflict(); }
            if (row.phase() == Phase.RECEIPT_DUE) {
                ActorMemoryEntry receipt = PaidTalkReceipt.entry(exact.actorId(), exact.characterId(), exact.buyerId(),
                        exact.aboutId(), exact.givenName(), exact.offeredAt());
                if (!JdbcCharacterMemoryRepository.receiptAccepted(connection, receipt)) { throw conflict(); }
                update(connection, exact, Phase.ACKNOWLEDGED, row.requestId(), row.completedAt());
            }
            return null;
        });
    }

    @Override public Optional<Pending> get(UUID offerId) throws SQLException {
        Objects.requireNonNull(offerId);
        return JdbcTransactions.run(data, connection -> read(connection, offerId, false));
    }

    @Override public List<Pending> pending(int limit, int offset) throws SQLException {
        if (limit < 1 || limit > 256 || offset < 0) { throw new IllegalArgumentException("Paid correlation page bound is 1..256."); }
        return JdbcTransactions.run(data, connection -> {
            List<Pending> result = new ArrayList<>();
            try (var query = connection.prepareStatement("SELECT * FROM " + TABLE + " WHERE pending_subject IS NOT NULL"
                    + " ORDER BY offered_second,offered_nano,offer_id LIMIT ? OFFSET ?")) {
                query.setInt(1, limit); query.setInt(2, offset);
                try (var rows = query.executeQuery()) { while (rows.next()) { result.add(decode(rows)); } }
            }
            return List.copyOf(result);
        });
    }

    @Override public boolean unresolved(UUID characterId, UUID buyerId, UUID aboutId) throws SQLException {
        return JdbcTransactions.run(data, connection -> unresolved(connection, characterId, buyerId, aboutId));
    }

    @Override public boolean unresolved(UUID characterId, UUID buyerId) throws SQLException {
        return JdbcTransactions.run(data, connection -> {
            try (var query = connection.prepareStatement("SELECT 1 FROM " + TABLE
                    + " WHERE memory_identity=? AND buyer_id=? AND pending_subject IS NOT NULL LIMIT 1")) {
                query.setObject(1, characterId); query.setObject(2, buyerId);
                try (var row = query.executeQuery()) { return row.next(); }
            }
        });
    }

    private static boolean unresolved(Connection connection, UUID character, UUID buyer, UUID about) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM " + TABLE
                + " WHERE memory_identity=? AND buyer_id=? AND pending_subject=? LIMIT 1")) {
            query.setObject(1, character); query.setObject(2, buyer); query.setObject(3, about);
            try (var result = query.executeQuery()) { return result.next(); }
        }
    }

    /** Retaining a payment acknowledgement prevents prose retention from silently charging for the same facts again. */
    private static boolean alreadyBought(Connection connection, Offer offer) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM " + TABLE
                + " WHERE memory_identity=? AND buyer_id=? AND about_id=? AND phase='ACKNOWLEDGED'"
                + " AND (offered_second>? OR (offered_second=? AND offered_nano>=?)) LIMIT 1")) {
            query.setObject(1,offer.characterId()); query.setObject(2,offer.buyerId()); query.setObject(3,offer.aboutId());
            query.setLong(4,offer.offeredAt().getEpochSecond()); query.setLong(5,offer.offeredAt().getEpochSecond());
            query.setInt(6,offer.offeredAt().getNano());
            try (var result=query.executeQuery()) { return result.next(); }
        }
    }

    private static Pending require(Connection connection, Offer exact) throws SQLException {
        var row = read(connection, exact.offerId(), true);
        if (row.isEmpty() || !row.orElseThrow().offer().equals(exact)) { throw conflict(); }
        return row.orElseThrow();
    }

    private static Optional<Pending> read(Connection connection, UUID id, boolean lock) throws SQLException {
        try (var query = connection.prepareStatement("SELECT * FROM " + TABLE + " WHERE offer_id=?" + (lock ? " FOR UPDATE" : ""))) {
            query.setObject(1, id);
            try (var result = query.executeQuery()) { return result.next() ? Optional.of(decode(result)) : Optional.empty(); }
        }
    }

    private static Pending decode(ResultSet row) throws SQLException {
        try {
            Offer offer = new Offer(row.getObject("offer_id", UUID.class), row.getObject("actor_id", UUID.class),
                    row.getObject("memory_identity", UUID.class), row.getObject("body_id", UUID.class),
                    row.getObject("buyer_id", UUID.class), row.getObject("about_id", UUID.class), row.getString("given_name"),
                    row.getInt("emeralds"), Instant.ofEpochSecond(row.getLong("offered_second"), row.getInt("offered_nano")),
                    Instant.ofEpochSecond(row.getLong("expires_second"), row.getInt("expires_nano")));
            Optional<Instant> at = row.getObject("completed_second") == null ? Optional.empty()
                    : Optional.of(Instant.ofEpochSecond(row.getLong("completed_second"), row.getInt("completed_nano")));
            return new Pending(offer, Phase.valueOf(row.getString("phase")), Optional.ofNullable(row.getObject("request_id", UUID.class)), at);
        } catch (RuntimeException corrupt) { throw new SQLException("Invalid paid-information correlation evidence.", corrupt); }
    }

    private static void update(Connection connection, Offer exact, Phase phase, Optional<UUID> request, Optional<Instant> at)
            throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE " + TABLE
                + " SET phase=?,request_id=?,completed_second=?,completed_nano=?,pending_subject=? WHERE offer_id=?")) {
            update.setString(1, phase.name()); update.setObject(2, request.orElse(null));
            if (at.isPresent()) {
                update.setLong(3, at.orElseThrow().getEpochSecond()); update.setInt(4, at.orElseThrow().getNano());
            } else { update.setNull(3, Types.BIGINT); update.setNull(4, Types.INTEGER); }
            update.setObject(5, phase == Phase.ACKNOWLEDGED || phase == Phase.NO_TRANSFER ? null : exact.aboutId());
            update.setObject(6, exact.offerId());
            if (update.executeUpdate() != 1) { throw conflict(); }
        }
    }

    private static SQLException conflict() { return new SQLException("Paid-information correlation does not match its acknowledged lifecycle."); }
}
