package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** An earlier version did not record how the engine ended a workflow, so nothing may be concluded about its workflows. */
class EngineEndMigrationTest {

    private static InstanceRecord row(JdbcInstanceStore store, String key, String engineId, InstanceStatus... path) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                new StartRequest("tenant", new Subject(SubjectKind.USER, "alice"), FakeEngine.PROBE, Map.of(), key), now),
                "test.insert").record();
        for (InstanceStatus status : path) {
            row = store.replace(row.successor(now, status, engineId, 0, null,
                    status == InstanceStatus.WAITING ? now : null), row.version(), "test.move", InstanceService.RUNTIME_ACTOR);
        }
        return row;
    }

    @Test
    void theEndOfWorkflowsThatWereStartedBeforeIsUnknown() throws Exception {
        try (var db = new ResourceExecutionMigrationTest.Database()) {
            db.migrate("77.14");
            var store = new JdbcInstanceStore(db.owner);
            row(store, "notPrepared", null);
            row(store, "starting", "e1", InstanceStatus.STARTING);
            row(store, "running", "e2", InstanceStatus.RUNNING);
            row(store, "waiting", "e3", InstanceStatus.RUNNING, InstanceStatus.WAITING);
            row(store, "cancelRequested", "e4", InstanceStatus.RUNNING, InstanceStatus.CANCEL_REQUESTED);
            row(store, "cancelled", "e5", InstanceStatus.RUNNING, InstanceStatus.CANCEL_REQUESTED, InstanceStatus.CANCELLED);
            row(store, "completed", "e6", InstanceStatus.RUNNING, InstanceStatus.COMPLETED);
            row(store, "failed", "e7", InstanceStatus.RUNNING, InstanceStatus.FAILED);

            db.migrate(null);
            row(store, "later", "e8", InstanceStatus.RUNNING);

            var ends = new TreeMap<String, String>();
            try (var connection = db.owner.getConnection(); var statement = connection.createStatement()) {
                try (var rows = statement.executeQuery("select idempotency_key, engine_end from task.instance")) {
                    while (rows.next()) {
                        ends.put(rows.getString(1), String.valueOf(rows.getString(2)));
                    }
                }
                assertThrows(SQLException.class, () -> statement.execute("update task.instance set engine_end = 'LOST'"));
            }
            assertEquals(new TreeMap<>(Map.of("notPrepared", "null", "starting", "UNKNOWN", "running", "UNKNOWN",
                    "waiting", "UNKNOWN", "cancelRequested", "UNKNOWN", "cancelled", "null", "completed", "null",
                    "failed", "null", "later", "null")), ends);
        }
    }
}
