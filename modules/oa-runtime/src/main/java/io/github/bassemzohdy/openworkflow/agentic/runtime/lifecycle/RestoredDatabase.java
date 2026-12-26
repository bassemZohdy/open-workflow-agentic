package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Notices that the database is a copy of the one that the application used before, for example a restored backup. Somebody has
 * to say first what it does not know any more. Otherwise its workflows would make calls again that they have made in the
 * original (docs/backup-and-restore.md).
 */
@ApplicationScoped
public class RestoredDatabase {
    private static final Logger LOG = Logger.getLogger(RestoredDatabase.class);

    private static final String HOW = "If nothing is lost, record the same time twice: insert into task.restore_point (lost_from, "
            + "lost_until, note) values (...). See docs/backup-and-restore.md";

    private final DataSource dataSource;

    @Inject
    public RestoredDatabase(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Before the engine restores anything. */
    void check(@Observes @Priority(0) StartupEvent start) {
        check();
    }

    public void check() {
        Transactions.inTransaction(dataSource, c -> {
            if (!is(c, "select has_function_privilege('pg_control_system()', 'execute')")) {
                LOG.warn("this database user may not call pg_control_system(), so nobody notices a restored database");
                return null;
            }
            Database now = read(c, """
                    select s.system_identifier, d.oid::bigint, left(pg_walfile_name(pg_current_wal_lsn()), 8)
                      from pg_control_system() s, pg_database d where d.datname = current_database()""");
            Database last = read(c, "select server, database_oid, timeline from task.database_identity order by id desc limit 1");
            if (now.equals(last)) {
                return null;
            }
            boolean uncertain = last != null && is(c, """
                    select exists (select from task.instance where status in ('STARTING', 'RUNNING', 'WAITING', 'CANCEL_REQUESTED'))
                       and not exists (select from task.restore_point
                                        where recorded_at > (select max(first_used) from task.database_identity))""");
            if (uncertain && !now.isAnother(last)) {
                LOG.warn("The database server was restored to a point in time, or replaced by its standby. If it lost anything, "
                        + "stop the application and record that first. " + HOW);
            } else if (uncertain) {
                throw new IllegalStateException("This database is a copy of the one that the application used before, and has "
                        + "unfinished workflows. They could repeat calls that they have made since the copy. Record first which "
                        + "time is lost. " + HOW);
            }
            try (var insert = c.prepareStatement(
                    "insert into task.database_identity (server, database_oid, timeline) values (?, ?, ?)")) {
                insert.setLong(1, now.server());
                insert.setLong(2, now.oid());
                insert.setString(3, now.timeline());
                insert.executeUpdate();
            }
            return null;
        });
    }

    private record Database(long server, long oid, String timeline) {
        /** Not only the server has a history of its own now, but this is another database. */
        boolean isAnother(Database other) {
            return server != other.server || oid != other.oid;
        }
    }

    private static Database read(Connection c, String select) throws SQLException {
        try (var statement = c.prepareStatement(select); var row = statement.executeQuery()) {
            return row.next() ? new Database(row.getLong(1), row.getLong(2), row.getString(3)) : null;
        }
    }

    private static boolean is(Connection c, String question) throws SQLException {
        try (var select = c.prepareStatement(question); var row = select.executeQuery()) {
            return row.next() && row.getBoolean(1);
        }
    }
}
