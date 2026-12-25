package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A service that never answers must not keep a thread and a place for ever. */
@QuarkusTest
@TestProfile(SilentServiceTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class SilentServiceTest extends WorkflowApiSupport {

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.flow.http.client.read-timeout", "1000", "agentic.calls.max-concurrent-per-service", "1",
                    "agentic.calls.max-concurrent", "2");
        }
    }

    @Test
    void theStepFailsAndTheNextCallGetsItsPlace() throws Exception {
        String tenant = "silent-" + id();
        try (var silent = new SlowService(); var other = new SlowService()) {
            silent.stopAnswering();
            for (String order : new String[] {"a", "b"}) {
                String instance = start(tenant, "load-test/caught", Map.of("service", silent.address(order),
                        "other", other.address(order)));
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
                assertEquals("{\"status\":408,\"kind\":\"communication\"}", other.body(order + "/tell").replace(" ", ""));
            }
            assertEquals(List.of("a/ask", "b/ask"), silent.requests(), "nothing is repeated by itself");
        }
    }
}
