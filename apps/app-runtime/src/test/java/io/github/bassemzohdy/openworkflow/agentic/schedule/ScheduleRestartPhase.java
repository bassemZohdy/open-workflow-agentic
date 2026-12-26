package io.github.bassemzohdy.openworkflow.agentic.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The two lives of the application for {@link ScheduleRestartTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(ScheduleRestartPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
class ScheduleRestartPhase extends WorkflowApiSupport {

    static final String TENANT = "schedule-restart";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "agentic.schedule.check-cron", "* * * * * ?"));
            for (String name : List.of("a-while-down", "stopped")) {
                Map.of("tenant", TENANT, "definition", "schedule-test/report", "version", "1.0.0", "owner", "owner-of-" + name,
                        "cron", "0 0 6 * * ?", "time-field", "plannedTime", "input",
                        "{\"effectUrl\":\"http://localhost:" + settings.get("quarkus.http.test-port") + "/dev/lifecycle/effects\"}")
                        .forEach((key, value) -> settings.put("agentic.schedule.starts." + name + "." + key, value));
            }
            return settings;
        }
    }

    private void execute(String statement) throws SQLException {
        try (var connection = dataSource.getConnection(); var execution = connection.createStatement()) {
            execution.execute(statement);
        }
    }

    /** The crash comes after the start of a workflow and before its time is noted. */
    @Test
    void startAndCrash() throws Exception {
        until("both schedules", () -> count("task.schedule where tenant = ?", TENANT) == 2);
        execute("create sequence task.test_reached");
        execute("""
                create function task.test_stop() returns trigger language plpgsql as $$
                begin
                  if new.name = 'stopped' and old.checked_until < now() - interval '1 hour' then
                    perform nextval('task.test_reached');
                    perform pg_sleep(120);
                  end if;
                  return new;
                end $$""");
        // The first change is the one of this test, from a time within the last hour.
        execute("create trigger test_stop before update on task.schedule for each row execute function task.test_stop()");
        execute("update task.schedule set checked_until = now() - interval '1 day' where name = 'stopped'");
        until("the note", () -> count("task.test_reached where is_called") == 1);
        assertEquals(1, count("audit.event where event_type = 'schedule.started' and attributes ->> 'schedule.created' = 'true'"));
        RestartRun.crash(new Properties());
    }

    @Test
    void goOnAfterTheCrash() throws Exception {
        // The check that died still holds its job. Within 50 seconds db-scheduler notices that and runs it again: it misses
        // the signs of life for 30 seconds, and looks every 10 seconds for such jobs, and for those that are due.
        until("the notes", Duration.ofSeconds(90),
                () -> count("task.schedule where tenant = ? and checked_until > now() - interval '1 hour'", TENANT) == 2);
        until("the ends", () -> count("task.instance where tenant = ? and status = 'COMPLETED'", TENANT) == 2);
        assertEquals(2, count("task.instance where tenant = ?", TENANT));
    }
}
