package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanQuarkusProcessRunner;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** That a definition cannot be used is not left to be found out by a workflow that is missing. */
class UnusableDefinitionsTest {

    @Test
    void theApplicationDoesNotStartAndNamesEachOfThem() throws Exception {
        String printed = HumanQuarkusProcessRunner.run(UnusableDefinitionsPhase.class.getName() + "#start", Map.of(), 1);
        assertFalse(printed.contains(UnusableDefinitionsPhase.STARTED), printed);
        assertFalse(printed.contains("Workflow definitions warmup complete"), "nothing may have been restored before\n" + printed);
        assertTrue(printed.contains("workflow definitions that cannot be used, by reason: {"
                + "java.lang.IllegalArgumentException: a human decision cannot start a workflow="
                + "[unusable:started-by-a-person, unusable:started-by-a-person:1.0.0], "
                + "java.lang.IllegalArgumentException: a listen for a human decision can only name the event type "
                + "io.openworkflow.human.decision.v1 and the source urn:openworkflow:human-decision="
                + "[unusable:other-human-decision, unusable:other-human-decision:1.0.0], "
                + "java.lang.IllegalArgumentException: the time limit of the whole workflow has to be a fixed time="
                + "[unusable:calculated-limit, unusable:calculated-limit:1.0.0], "
                + "remove its \"schedule\", and approve the times with agentic.schedule.starts or the events with agentic.events.starts="
                + "[unusable:own-schedule-after, unusable:own-schedule-after:1.0.0, "
                + "unusable:own-schedule-cron, unusable:own-schedule-cron:1.0.0, "
                + "unusable:own-schedule-event, unusable:own-schedule-event:1.0.0, "
                + "unusable:own-schedule-every, unusable:own-schedule-every:1.0.0]}"), printed);
    }
}
