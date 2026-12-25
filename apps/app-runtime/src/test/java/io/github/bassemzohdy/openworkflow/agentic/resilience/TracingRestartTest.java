package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import org.junit.jupiter.api.Test;

/** A workflow that goes on in another process goes on in the same trace. */
class TracingRestartTest {

    @Test
    void theTraceGoesOnInTheNextProcess() throws Exception {
        RestartRun.of(TracingRestartPhase.class, "beginAndCrash", (database, known) -> { }, "goOn", (database, known) -> {
            try (var statement = database.createStatement(); var row = statement.executeQuery(
                    "select status from task.instance")) {
                row.next();
                assertEquals("COMPLETED", row.getString(1));
            }
        });
    }
}
