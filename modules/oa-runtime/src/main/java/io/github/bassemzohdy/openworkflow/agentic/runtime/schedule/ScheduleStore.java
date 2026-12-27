package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;

/** Up to when the planned times of each schedule have been looked at ({@code task.schedule}). */
@ApplicationScoped
class ScheduleStore {

    /** A schedule belongs to a tenant. An entry of the same name for another tenant is another schedule. */
    record Key(String tenant, String name) {
    }

    private final DataSource dataSource;

    @Inject
    ScheduleStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** Every schedule that is known, also if it is not approved any more. */
    Map<Key, Instant> checkedUntil() {
        return Transactions.inTransaction(dataSource, connection -> {
            Map<Key, Instant> known = new HashMap<>();
            try (var select = connection.prepareStatement("select tenant, name, checked_until from task.schedule");
                 var rows = select.executeQuery()) {
                while (rows.next()) {
                    known.put(new Key(rows.getString(1), rows.getString(2)), rows.getTimestamp(3).toInstant());
                }
            }
            return known;
        });
    }

    /** The planned times of a new schedule count from now on. A schedule that is known keeps what it has missed. */
    void begin(Key schedule, Instant now) {
        Transactions.inTransaction(dataSource, connection -> {
            try (var insert = connection.prepareStatement("insert into task.schedule (tenant, name, checked_until) values (?, ?, ?) "
                    + "on conflict (tenant, name) do nothing")) {
                insert.setString(1, schedule.tenant());
                insert.setString(2, schedule.name());
                insert.setTimestamp(3, Timestamp.from(now));
                return insert.executeUpdate();
            }
        });
    }

    /** The end of the time that a restored database knows nothing of, if it is after this moment; else this moment. */
    Instant lostUntil(Instant checkedUntil) {
        return Transactions.inTransaction(dataSource, connection -> {
            try (var select = connection.prepareStatement(
                    "select max(lost_until) from task.restore_point where lost_from < lost_until and lost_until > ?")) {
                select.setTimestamp(1, Timestamp.from(checkedUntil));
                try (var row = select.executeQuery()) {
                    Timestamp lost = row.next() ? row.getTimestamp(1) : null;
                    return lost == null ? checkedUntil : lost.toInstant();
                }
            }
        });
    }

    /** All planned times between these are done with. Nothing happens if somebody else has changed the note meanwhile. */
    void checked(Key schedule, Instant since, Instant until) {
        Transactions.inTransaction(dataSource, connection -> {
            try (var update = connection.prepareStatement(
                    "update task.schedule set checked_until = ? where tenant = ? and name = ? and checked_until = ?")) {
                update.setTimestamp(1, Timestamp.from(until));
                update.setString(2, schedule.tenant());
                update.setString(3, schedule.name());
                update.setTimestamp(4, Timestamp.from(since));
                return update.executeUpdate();
            }
        });
    }

    /** Whoever approves this schedule again gets a new one. Nothing happens if another process has looked at it meanwhile. */
    void forget(Key schedule, Instant checkedUntil) {
        Transactions.inTransaction(dataSource, connection -> {
            try (var delete = connection.prepareStatement("delete from task.schedule where tenant = ? and name = ? "
                    + "and checked_until = ?")) {
                delete.setString(1, schedule.tenant());
                delete.setString(2, schedule.name());
                delete.setTimestamp(3, Timestamp.from(checkedUntil));
                return delete.executeUpdate();
            }
        });
    }
}
