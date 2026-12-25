package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** An earlier version did not record how the engine ended a workflow, so nothing may be concluded about its workflows. */
class EngineEndMigrationTest {

    /** As an earlier version left it. For some of these rows the present store writes a column that did not exist yet. */
    static void row(DataSource owner, String key, String engineId, InstanceStatus status) throws SQLException {
        new JdbcInstanceStore(owner).insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                new StartRequest("tenant", new Subject(SubjectKind.USER, "alice"), FakeEngine.PROBE, Map.of(), key),
                Instant.now().truncatedTo(ChronoUnit.MICROS)), "test.insert");
        try (var connection = owner.getConnection(); var update = connection.prepareStatement(
                "update task.instance set status = ?, engine_instance_id = ? where idempotency_key = ?")) {
            update.setString(1, status.name());
            update.setString(2, engineId);
            update.setString(3, key);
            assertEquals(1, update.executeUpdate());
        }
    }

    /** What the column says about each row, by the key of the row. */
    static Map<String, String> values(DataSource owner, String column) throws SQLException {
        var values = new TreeMap<String, String>();
        try (var connection = owner.getConnection(); var statement = connection.createStatement();
                var rows = statement.executeQuery("select idempotency_key, " + column + " from task.instance")) {
            while (rows.next()) {
                values.put(rows.getString(1), String.valueOf(rows.getString(2)));
            }
        }
        return values;
    }

    @Test
    void theEndOfWorkflowsThatWereStartedBeforeIsUnknown() throws Exception {
        try (var db = new ResourceExecutionMigrationTest.Database()) {
            db.migrate("77.14");
            row(db.owner, "notPrepared", null, InstanceStatus.STARTING);
            row(db.owner, "starting", "e1", InstanceStatus.STARTING);
            row(db.owner, "running", "e2", InstanceStatus.RUNNING);
            row(db.owner, "waiting", "e3", InstanceStatus.WAITING);
            row(db.owner, "cancelRequested", "e4", InstanceStatus.CANCEL_REQUESTED);
            row(db.owner, "cancelled", "e5", InstanceStatus.CANCELLED);
            row(db.owner, "completed", "e6", InstanceStatus.COMPLETED);
            row(db.owner, "failed", "e7", InstanceStatus.FAILED);

            db.migrate("77.15");
            row(db.owner, "later", "e8", InstanceStatus.RUNNING);

            assertEquals(Map.of("notPrepared", "null", "starting", "UNKNOWN", "running", "UNKNOWN", "waiting", "UNKNOWN",
                    "cancelRequested", "UNKNOWN", "cancelled", "null", "completed", "null", "failed", "null", "later",
                    "null"), values(db.owner, "engine_end"));
            try (var connection = db.owner.getConnection(); var statement = connection.createStatement()) {
                assertThrows(SQLException.class, () -> statement.execute("update task.instance set engine_end = 'LOST'"));
            }
        }
    }
}
