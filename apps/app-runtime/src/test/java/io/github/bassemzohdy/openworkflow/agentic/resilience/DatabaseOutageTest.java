package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import org.junit.jupiter.api.Test;

/** The database fails while many workflows run. The next process goes on with all of them. */
class DatabaseOutageTest {

    @Test
    void theProcessAsksForANewOneThatLosesNothing() throws Exception {
        RestartRun.of(DatabaseOutagePhase.class, "loseTheDatabase", (database, known) -> { }, "goOn", (database, known) -> {
            try (var statement = database.createStatement(); var rows = statement.executeQuery(
                    "select status, count(*) from task.instance group by status")) {
                rows.next();
                assertEquals("COMPLETED " + DatabaseOutagePhase.WORKFLOWS, rows.getString(1) + " " + rows.getInt(2));
            }
        });
    }
}
