package ai.epic.minds.runtime.budget;

import ai.epic.minds.memory.JdbcTransactions;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;

/** One irreversible reservation per explicitly selected smoke UUID, independent of world-bound data. */
public final class JdbcSmokeAllowance {
    private final DataSource data;
    public JdbcSmokeAllowance(DataSource data) {this.data=Objects.requireNonNull(data);}

    /** Startup worker only. Reusing a run verifies its existing row and NEVER replenishes its reservation. */
    public void prepare(UUID run) throws SQLException {
        Objects.requireNonNull(run);
        JdbcTransactions.run(data,connection->{
            try(var read=connection.prepareStatement("SELECT reservations,reservation_id FROM epicai_minds_smoke_allowances WHERE run_id=?")) {
                read.setObject(1,run);
                try(var row=read.executeQuery()) {if(row.next()) {validate(row);return null;}}
            }
            try(var insert=connection.prepareStatement("INSERT INTO epicai_minds_smoke_allowances(run_id,reservations) VALUES (?,0)")) {
                insert.setObject(1,run);insert.executeUpdate();
            }
            return null;
        });
    }
    /** A successful commit alone authorizes ONE delegation to the provider. Repeating even the same token is refused. */
    public boolean reserve(UUID run,UUID reservation) throws SQLException {
        Objects.requireNonNull(run);Objects.requireNonNull(reservation);
        return JdbcTransactions.run(data,connection->{
            try(var update=connection.prepareStatement("UPDATE epicai_minds_smoke_allowances SET reservations=1,reservation_id=?"
                    +" WHERE run_id=? AND reservations=0 AND reservation_id IS NULL")) {
                update.setObject(1,reservation);update.setObject(2,run);
                if(update.executeUpdate()==1)return true;
            }
            try(var read=connection.prepareStatement("SELECT reservations,reservation_id FROM epicai_minds_smoke_allowances WHERE run_id=?")) {
                read.setObject(1,run);
                try(var row=read.executeQuery()) {
                    if(!row.next())throw new SQLException("Smoke allowance row is missing; dispatch refused.");
                    validate(row);return false;
                }
            }
        });
    }
    private static void validate(ResultSet row) throws SQLException {
        int used=row.getInt(1);UUID reservation=row.getObject(2,UUID.class);
        if((used!=0 && used!=1) || ((used==1)!=(reservation!=null)))throw new SQLException("Invalid smoke allowance evidence.");
    }
}
