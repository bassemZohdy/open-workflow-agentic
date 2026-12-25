package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.EngineEndMigrationTest.row;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.EngineEndMigrationTest.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An earlier version did not record whether the engine had begun a workflow, so its workflows are never started again. */
class EngineStartMigrationTest {

    private static InstanceRecord move(JdbcInstanceStore store, InstanceRecord row, InstanceStatus status, String engineId) {
        return store.replace(row.successor(Instant.now().truncatedTo(ChronoUnit.MICROS), status, engineId, 0, null, null),
                row.version(), "test.move", InstanceService.RUNTIME_ACTOR);
    }

    @Test
    void theBeginningOfWorkflowsThatWereStartedBeforeIsUnknown() throws Exception {
        try (var db = new ResourceExecutionMigrationTest.Database()) {
            db.migrate("77.16");
            row(db.owner, "notPrepared", null, InstanceStatus.STARTING);
            row(db.owner, "starting", "e1", InstanceStatus.STARTING);
            row(db.owner, "running", "e2", InstanceStatus.RUNNING);

            db.migrate(null);
            var store = new JdbcInstanceStore(db.owner);
            // The start of this one went no further before the upgrade, and this version prepares it.
            InstanceRecord prepared = move(store, store.findByKey("tenant", "notPrepared").orElseThrow(),
                    InstanceStatus.STARTING, "e3");
            assertEquals(Map.of("notPrepared", "PREPARED", "starting", "null", "running", "null"),
                    values(db.owner, "engine_start"));
            move(store, prepared, InstanceStatus.RUNNING, "e3");
            move(store, store.findByKey("tenant", "starting").orElseThrow(), InstanceStatus.RUNNING, "e1");
            assertEquals(Map.of("notPrepared", "PREPARED", "starting", "null", "running", "null"),
                    values(db.owner, "engine_start"), "only the engine's first record changes it");

            // Only the preparation of a start is recorded as one.
            row(db.owner, "moved", null, InstanceStatus.STARTING);
            move(store, store.findByKey("tenant", "moved").orElseThrow(), InstanceStatus.RUNNING, "e4");
            assertEquals("null", values(db.owner, "engine_start").get("moved"));

            var scan = new RegistryScan(db.owner);
            assertTrue(scan.isPrepared(prepared.id().value()));
            assertFalse(scan.isPrepared(store.findByKey("tenant", "starting").orElseThrow().id().value()));
            try (var connection = db.owner.getConnection(); var statement = connection.createStatement()) {
                statement.execute("update task.instance set engine_start = 'STARTED' where engine_instance_id = 'e3'");
                assertFalse(scan.isPrepared(prepared.id().value()));
                assertThrows(SQLException.class, () -> statement.execute("update task.instance set engine_start = 'LOST'"));
                row(db.owner, "next", null, InstanceStatus.STARTING);
                assertThrows(SQLException.class, () -> statement.execute("update task.instance set engine_start = 'PREPARED' "
                        + "where idempotency_key = 'next'"), "there is nothing to start without the engine's id");
            }
        }
    }
}
