package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun.Life;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun.Look;
import io.github.bassemzohdy.openworkflow.agentic.testkit.acceptance.Acceptance;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Workflows keep their version while releases come and go (WP-302). */
class VersionRolloutTest {

    private static final String CHANGED = "its definition has other content now than when it began, under the same version";

    @Test
    @Acceptance(value = "T28", requirements = {"M09", "M21"})
    void aWorkflowGoesOnWithTheDefinitionItBeganWith() throws Exception {
        Look nothing = (database, known) -> { };
        List<String> printed = RestartRun.of(VersionRolloutPhase.class, new Life("firstRelease", nothing), new Life("rollout", nothing),
                new Life("rollback", nothing), new Life("changed", nothing), new Life("corrected", (database, known) -> {
                    try (var statement = database.createStatement(); var row = statement.executeQuery(
                            "select count(*), count(*) filter (where status = 'COMPLETED') from task.instance")) {
                        row.next();
                        assertEquals(7, row.getInt(1));
                        assertEquals(7, row.getInt(2));
                    }
                }));
        for (int life = 0; life < printed.size(); life++) {
            assertEquals(life == 3, printed.get(life).contains(CHANGED), "life " + (life + 1) + "\n" + printed.get(life));
        }
    }
}
