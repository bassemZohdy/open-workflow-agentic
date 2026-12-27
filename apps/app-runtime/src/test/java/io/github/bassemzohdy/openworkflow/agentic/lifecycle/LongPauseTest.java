package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A step that waits for a time, in the running application (WP-109). RepeatedStepsRestoreTest restarts such workflows. */
@QuarkusTest
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class LongPauseTest extends WorkflowApiSupport {

    @Test
    void aPauseMayBeLongerThanAWaitForSomebody() throws Exception {
        String tenant = "pause-" + id();
        Instant end = Instant.now().plus(Duration.ofDays(3));
        String instance = start(tenant, "lifecycle-test/long-pause", Map.of());
        InstanceRecord row = until("the pause", () -> {
            InstanceRecord now = row(tenant, instance);
            return now.status() == InstanceStatus.WAITING ? now : null;
        });
        // Three days, and then the usual one. With only the usual one the workflow would be cancelled during its pause.
        Duration more = Duration.between(end, row.waitDeadline());
        assertTrue(more.compareTo(Duration.ofHours(24)) >= 0 && more.compareTo(Duration.ofHours(25)) < 0, more.toString());

        Map<String, Object> pause = open(tenant, instance).getFirst();
        assertEquals("pause", pause.get("kind"));
        assertEquals("do/0/pause", pause.get("step"));
        Duration shown = Duration.between(end, Instant.parse((String) pause.get("until")));
        assertTrue(!shown.isNegative() && shown.compareTo(Duration.ofMinutes(1)) < 0, shown.toString());

        cancelWorkflow(tenant, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        // The registry can be told before the records are deleted.
        until("the end of the records", () -> count("task.pause where workflow_id = ?", row.engineInstanceId()) == 0
                && count("public.workflowinstanceentity where instanceid = ?", row.engineInstanceId()) == 0);
    }
}
