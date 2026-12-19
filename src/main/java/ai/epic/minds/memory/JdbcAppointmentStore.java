package ai.epic.minds.memory;

import java.sql.*;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;

/** Transactional appointment admission and restart uncertainty, sharing the character-memory database. */
public final class JdbcAppointmentStore implements AppointmentStore {
    private final DataSource data;
    private final AppointmentAuthority authority;
    public JdbcAppointmentStore(DataSource data,AppointmentAuthority authority) {
        this.data=Objects.requireNonNull(data);this.authority=Objects.requireNonNull(authority);
    }

    /** Same transaction as the accepted summary and source receipt; never called for duplicate sources. */
    static void record(Connection connection, ActorMemoryEntry entry,long order,AppointmentAuthority authority) throws SQLException {
        var agreed=AppointmentAgreement.from(entry);
        if(agreed.isEmpty()) return;
        var value=agreed.orElseThrow();
        supersede(connection,value.characterId(),value.playerId(),authority);
        try(var insert=connection.prepareStatement("INSERT INTO epicai_minds_appointments (memory_identity,source_id,"
                +"actor_id,player_id,place_label,day_time,agreed_second,agreed_nano,commit_order,attempts,state)"
                +" VALUES (?,?,?,?,?,?,?,?,?,0,'PENDING')")) {
            insert.setObject(1,value.characterId());insert.setObject(2,value.sourceId());insert.setObject(3,value.actorId());
            insert.setObject(4,value.playerId());insert.setString(5,value.meeting().where());insert.setString(6,value.meeting().when());
            insert.setLong(7,value.at().getEpochSecond());insert.setInt(8,value.at().getNano());insert.setLong(9,order);insert.executeUpdate();
        }
    }
    /** A new agreement or whole-person forgetting invalidates known pending work, never pretending an in-flight call was cancelled. */
    static void supersede(Connection connection,UUID character,UUID player,AppointmentAuthority authority) throws SQLException {
        authority.invalidate(character,player);
        try(var update=connection.prepareStatement("UPDATE epicai_minds_appointments SET state="
                +"CASE WHEN state='SUBMITTING' THEN 'REVIEW' ELSE 'SUPERSEDED' END,superseded=TRUE"
                +" WHERE memory_identity=? AND player_id=? AND state IN ('PENDING','SUBMITTING')")) {
            update.setObject(1,character);update.setObject(2,player);update.executeUpdate();
        }
    }
    @Override public void recover() throws SQLException {
        authority.revokeAll();
        JdbcTransactions.run(data,connection->{
            try(var update=connection.prepareStatement("UPDATE epicai_minds_appointments SET state='REVIEW',superseded=FALSE WHERE state IN ('SUBMITTING','REVIEW')")){update.executeUpdate();}
            return null;
        });
    }
    @Override public List<Pending> pending(Instant now,int limit,int offset) throws SQLException {
        Objects.requireNonNull(now);
        if(limit<1 || limit>256 || offset<0) throw new IllegalArgumentException("Appointment read bound is 1..256.");
        return JdbcTransactions.run(data,connection->{
            var result=new ArrayList<Pending>();
            try(var read=connection.prepareStatement("SELECT * FROM epicai_minds_appointments WHERE state='PENDING'"
                    +" AND (agreed_second>? OR (agreed_second=? AND agreed_nano>?))"
                    +" ORDER BY agreed_second,agreed_nano,memory_identity,source_id LIMIT ? OFFSET ?")) {
                Instant earliest=now.minus(AppointmentAgreement.OPEN_FOR);
                read.setLong(1,earliest.getEpochSecond());read.setLong(2,earliest.getEpochSecond());read.setInt(3,earliest.getNano());read.setInt(4,limit);read.setInt(5,offset);
                try(var row=read.executeQuery()) {while(row.next()) result.add(read(row));}
            }
            return List.copyOf(result);
        });
    }
    @Override public Optional<AppointmentAuthority.Lease> begin(Pending expected) throws SQLException {
        var lease=authority.capture(expected);
        boolean admitted=false;
        try {
            admitted=JdbcTransactions.run(data,connection->{
            try(var update=connection.prepareStatement("UPDATE epicai_minds_appointments SET state='SUBMITTING',attempts=attempts+1"
                    +" WHERE memory_identity=? AND source_id=? AND state='PENDING' AND attempts=? AND actor_id=? AND player_id=? AND place_label=?"
                    +" AND day_time=? AND agreed_second=? AND agreed_nano=?")) {
                update.setObject(1,expected.agreement().characterId());update.setObject(2,expected.agreement().sourceId());update.setInt(3,expected.attempts());
                bindAgreement(update,4,expected.agreement());
                return update.executeUpdate()==1;
            }
            });
            return admitted?Optional.of(lease):Optional.empty();
        } finally {if(!admitted)authority.discard(lease);}
    }
    @Override public void release(Pending expected) throws SQLException {
        JdbcTransactions.run(data,connection->{
            try(var update=connection.prepareStatement("UPDATE epicai_minds_appointments SET state='PENDING',attempts=attempts-1"
                    +" WHERE memory_identity=? AND source_id=? AND state='SUBMITTING' AND attempts=? AND actor_id=?"
                    +" AND player_id=? AND place_label=? AND day_time=? AND agreed_second=? AND agreed_nano=?")) {
                update.setObject(1,expected.agreement().characterId());update.setObject(2,expected.agreement().sourceId());
                update.setInt(3,expected.attempts()+1);bindAgreement(update,4,expected.agreement());
                if(update.executeUpdate()!=1) throw new SQLException("Unused appointment reservation no longer matches.");
            }
            return null;
        });
    }
    @Override public void resolve(Pending expected,State outcome,Optional<UUID> requestId) throws SQLException {
        Objects.requireNonNull(expected);Objects.requireNonNull(outcome);Objects.requireNonNull(requestId);
        if(outcome!=State.ACCEPTED && outcome!=State.PENDING && outcome!=State.REVIEW) throw new IllegalArgumentException("Invalid admission outcome.");
        if((outcome==State.ACCEPTED)!=requestId.isPresent()) throw new IllegalArgumentException("Only actual acceptance carries an owner request id.");
        State next=outcome==State.PENDING && expected.attempts()+1>=MAX_ATTEMPTS?State.EXHAUSTED:outcome;
        JdbcTransactions.run(data,connection->{
            try(var update=connection.prepareStatement("UPDATE epicai_minds_appointments SET state="
                    +"CASE WHEN state='REVIEW' AND ? IN ('PENDING','EXHAUSTED') THEN 'SUPERSEDED' ELSE ? END,request_id=?"
                    +" WHERE memory_identity=? AND source_id=? AND (state='SUBMITTING' OR (state='REVIEW' AND superseded=TRUE))"
                    +" AND attempts=? AND actor_id=? AND player_id=? AND place_label=? AND day_time=? AND agreed_second=? AND agreed_nano=?")) {
                update.setString(1,next.name());update.setString(2,next.name());update.setObject(3,requestId.orElse(null));
                update.setObject(4,expected.agreement().characterId());update.setObject(5,expected.agreement().sourceId());update.setInt(6,expected.attempts()+1);
                bindAgreement(update,7,expected.agreement());
                if(update.executeUpdate()!=1) throw new SQLException("Appointment outcome no longer matches its reserved attempt.");
            }
            return null;
        });
    }
    private static void bindAgreement(PreparedStatement query,int at,AppointmentAgreement value) throws SQLException {
        query.setObject(at++,value.actorId());query.setObject(at++,value.playerId());query.setString(at++,value.meeting().where());
        query.setString(at++,value.meeting().when());query.setLong(at++,value.at().getEpochSecond());query.setInt(at,value.at().getNano());
    }
    private static Pending read(ResultSet row) throws SQLException {
        try {
            var agreement=new AppointmentAgreement(row.getObject("source_id",UUID.class),row.getObject("actor_id",UUID.class),
                    row.getObject("memory_identity",UUID.class),row.getObject("player_id",UUID.class),
                    new ConversationRecollection.Meeting(row.getString("place_label"),row.getString("day_time")),
                    Instant.ofEpochSecond(row.getLong("agreed_second"),row.getInt("agreed_nano")));
            return new Pending(agreement,row.getInt("attempts"));
        } catch(RuntimeException invalid) {throw new SQLException("Invalid persisted appointment intent.",invalid);}
    }
}
