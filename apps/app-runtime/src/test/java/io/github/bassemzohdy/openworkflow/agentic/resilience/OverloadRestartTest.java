package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import org.junit.jupiter.api.Test;

/** The process stops while many workflows wait for a service, and all of them go on at once in the next one. */
class OverloadRestartTest {

    @Test
    void theNextProcessCanCarryAllThatWaited() throws Exception {
        RestartRun.of(OverloadRestartPhase.class, "waitAndCrash", (database, known) -> { }, "goOn", (database, known) -> {
            try (var statement = database.createStatement(); var rows = statement.executeQuery(
                    "select status, count(*) from task.instance group by status")) {
                rows.next();
                assertEquals("COMPLETED " + OverloadRestartPhase.WORKFLOWS, rows.getString(1) + " " + rows.getInt(2));
            }
        });
    }
}
