package io.github.bassemzohdy.openworkflow.agentic.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A planned time starts one workflow, also if the process crashes right then or does not run at that time. */
class ScheduleRestartTest {

    @Test
    void aCrashRepeatsNoStartAndLosesNone() throws Exception {
        RestartRun.of(ScheduleRestartPhase.class, "startAndCrash", (database, known) -> {
            try (var statement = database.createStatement()) {
                statement.execute("drop function task.test_stop() cascade");
                // The application was down for three days.
                statement.execute("update task.schedule set checked_until = checked_until - interval '3 days' where name = 'a-while-down'");
            }
        }, "goOnAfterTheCrash", (database, known) -> {
            assertEquals(List.of("stopped true null", "a-while-down true 2", "stopped false null"), audited(database));
            assertEquals(1, instances(database, "stopped"));
            assertEquals(1, instances(database, "a-while-down"));
        });
    }

    private static List<String> audited(Connection database) throws SQLException {
        List<String> all = new ArrayList<>();
        try (var select = database.createStatement(); var row = select.executeQuery("""
                select resource_id, attributes ->> 'schedule.created', attributes ->> 'schedule.missed'
                from audit.event where event_type = 'schedule.started' order by chain_id, seq""")) {
            while (row.next()) {
                all.add(row.getString(1) + " " + row.getString(2) + " " + row.getString(3));
            }
        }
        return all;
    }

    private static int instances(Connection database, String schedule) throws SQLException {
        try (var select = database.prepareStatement("select count(*) from task.instance where tenant = ? and owner_id = ?")) {
            select.setString(1, ScheduleRestartPhase.TENANT);
            select.setString(2, "owner-of-" + schedule);
            try (var row = select.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }
}
