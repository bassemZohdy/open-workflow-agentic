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
        write(schedule, now, "nothing");
    }

    /** All planned times up to this one are done with. */
    void checked(Key schedule, Instant until) {
        write(schedule, until, "update set checked_until = excluded.checked_until");
    }

    private void write(Key schedule, Instant until, String ifKnown) {
        Transactions.inTransaction(dataSource, connection -> {
            try (var insert = connection.prepareStatement("insert into task.schedule (tenant, name, checked_until) values (?, ?, ?) "
                    + "on conflict (tenant, name) do " + ifKnown)) {
                insert.setString(1, schedule.tenant());
                insert.setString(2, schedule.name());
                insert.setTimestamp(3, Timestamp.from(until));
                return insert.executeUpdate();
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
