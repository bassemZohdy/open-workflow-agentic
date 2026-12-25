package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The time limit that a definition sets for the whole workflow, in the running application (WP-109). */
@QuarkusTest
@TestProfile(OverdueWorkflowTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class OverdueWorkflowTest extends WorkflowApiSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT0.5S",
                    "agentic.reconciler.max-lifetime", "PT1H");
        }
    }

    @Test
    void aWorkflowThatTakesTooLongIsCancelled() throws Exception {
        String tenant = "overdue-" + id();
        String instance = start(tenant, "lifecycle-test/limited", Map.of());
        InstanceRecord row = row(tenant, instance);
        assertEquals(1, count("task.instance_lifetime where instance_id = ? and deadline = ?", instance,
                Timestamp.from(row.createdAt().plusSeconds(2))), "the limit of the definition is the shorter one");

        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        assertEquals(List.of("first"), effects(tenant, instance));
        assertTrue(instances.history(row.id()).stream().anyMatch(entry -> "reconciler.lifetime.exceeded".equals(entry.reason())));
    }
}
