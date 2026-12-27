package io.github.bassemzohdy.openworkflow.agentic.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.HistoryEntry;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.schedule.ScheduleSettings;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The deployment approves schedules, and the running application starts their workflows by itself. */
@QuarkusTest
@TestProfile(ScheduledWorkflowTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class ScheduledWorkflowTest extends WorkflowApiSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String tenant = "schedules-" + UUID.randomUUID();
            Map<String, String> settings = new HashMap<>(Map.of("agentic.schedule.check-cron", "* * * * * ?"));
            try (ServerSocket free = new ServerSocket(0)) {
                // The input of a schedule is a setting, so the port has to be known before the application starts.
                settings.put("quarkus.http.test-port", Integer.toString(free.getLocalPort()));
                for (String name : List.of("report", "quiet", "later", "restored")) {
                    schedule(settings, tenant, name, "schedule-test/report", free.getLocalPort());
                }
                schedule(settings, tenant, "a-removed-one", "schedule-test/removed", free.getLocalPort());
            } catch (IOException none) {
                throw new UncheckedIOException(none);
            }
            return settings;
        }

        /** The owner of each workflow tells its schedule. */
        private static void schedule(Map<String, String> settings, String tenant, String name, String definition, int port) {
            Map.of("tenant", tenant, "definition", definition, "version", "1.0.0", "owner", "owner-of-" + name,
                    "cron", "0 0 6 * * ?", "zone", "Asia/Kolkata", "time-field", "plannedTime",
                    "input", "{\"effectUrl\":\"http://localhost:" + port + "/dev/lifecycle/effects\"}")
                    .forEach((key, value) -> settings.put("agentic.schedule.starts." + name + "." + key, value));
        }
    }

    @Inject ScheduleSettings settings;
    @Inject MeterRegistry metrics;

    private String tenant() {
        return settings.starts().get("report").tenant();
    }

    /** As if nobody had looked at this schedule for so many days. */
    private void setBack(int days, String... names) throws SQLException {
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement(
                "update task.schedule set checked_until = now() - ? * interval '1 day' where tenant = ? and name = any (?)")) {
            update.setInt(1, days);
            update.setString(2, tenant());
            update.setArray(3, connection.createArrayOf("text", names));
            assertEquals(names.length, update.executeUpdate());
        }
    }

    private List<String> started(String schedule) throws SQLException {
        try (var connection = dataSource.getConnection(); var select = connection.prepareStatement(
                "select id from task.instance where tenant = ? and owner_kind = 'SERVICE' and owner_id = ?")) {
            select.setString(1, tenant());
            select.setString(2, "owner-of-" + schedule);
            List<String> ids = new java.util.ArrayList<>();
            try (var row = select.executeQuery()) {
                while (row.next()) {
                    ids.add(row.getString(1));
                }
            }
            return ids;
        }
    }

    private double counted(String outcome) {
        var counter = metrics.find("agentic.schedule.starts").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void theLatestTimeThatWasMissedStartsOneWorkflow() throws Exception {
        setBack(3, "report");
        String instance = until("the workflow", () -> started("report").stream().findFirst().orElse(null));
        InstanceRecord row = row(tenant(), instance);
        assertEquals(new Subject(SubjectKind.SERVICE, "owner-of-report"), row.owner());
        assertEquals("schedule-test/report", row.definition().definitionId());
        Instant planned = Instant.parse((String) row.input().get("plannedTime"));
        assertTrue(planned.toString().endsWith("T00:30:00Z"), "six o'clock in Kolkata: " + planned);
        assertTrue(planned.isAfter(Instant.now().minus(Duration.ofDays(1)).minusSeconds(60)) && planned.isBefore(Instant.now()));
        HistoryEntry first = instances.history(row.id()).getFirst();
        assertEquals("start.schedule", first.reason());
        assertEquals(new Subject(SubjectKind.SERVICE, "system:schedule"), first.actor());
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("report of " + planned), effects(tenant(), instance));
        String audited = "audit.event where instance_id = ? and event_type = 'schedule.started' and resource_id = 'report' "
                + "and tenant_id = ? and attributes ->> 'schedule.time' = ? and attributes ->> 'schedule.created' = ?";
        assertEquals(1, count(audited + " and attributes ->> 'schedule.missed' = '2'", instance, tenant(), planned.toString(), "true"));

        setBack(1, "report"); // As if the process had stopped before it noted the start.
        until("the next look", () -> count(audited, instance, tenant(), planned.toString(), "false") == 1);
        until("its note", () -> count("task.schedule where tenant = ? and name = 'report' and checked_until > now() - interval '1 hour'",
                tenant()) == 1);
        assertEquals(List.of(instance), started("report"));
        assertEquals(List.of("report of " + planned), effects(tenant(), instance));
    }

    @Test
    void aMissingDefinitionHoldsUpNoOtherSchedule() throws Exception {
        double failed = counted("failed");
        setBack(1, "a-removed-one", "later");
        String instance = until("the other workflow", () -> started("later").stream().findFirst().orElse(null));
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        until("a second attempt", () -> counted("failed") >= failed + 2);
        assertEquals(List.of(), started("a-removed-one"));
        assertEquals(1, count("task.schedule where tenant = ? and name = 'a-removed-one' and checked_until < now() - interval '1 hour'",
                tenant()), "its time is not lost");
    }

    /** Nobody knows whether they have started their workflows, for example payments. */
    @Test
    void timesThatARestoredDatabaseHasLostStartNothing() throws Exception {
        double missed = counted("missed");
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("insert into task.restore_point (lost_from, lost_until, note) "
                    + "values (now() - interval '4 days', now(), 'schedules')");
            try {
                setBack(3, "restored");
                until("the next look", () -> count("task.schedule where tenant = ? and name = 'restored' "
                        + "and checked_until > now() - interval '1 hour'", tenant()) == 1);
            } finally {
                statement.execute("delete from task.restore_point where note = 'schedules'");
            }
        }
        assertEquals(List.of(), started("restored"));
        assertEquals(missed + 3, counted("missed"));
    }

    @Test
    void aNewScheduleWaitsForItsNextTime() throws Exception {
        until("the first look", () -> count("task.schedule where tenant = ? and name = 'quiet' and checked_until > now() - interval '1 hour'",
                tenant()) == 1);
        assertEquals(List.of(), started("quiet"));
    }
}
