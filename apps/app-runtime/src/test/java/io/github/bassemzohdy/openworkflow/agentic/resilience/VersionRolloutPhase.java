package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The releases of {@link VersionRolloutTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(VersionRolloutPhase.Release.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = VersionRolloutPhase.Service.class, restrictToAnnotatedClass = true)
class VersionRolloutPhase extends WorkflowApiSupport {

    private static final String TENANT = "released";
    /** The definitions of each life. */
    private static final List<String> RELEASES = List.of("flow-release-1", "flow-release-2", "flow-release-1", "flow-release-changed",
            "flow-release-2");
    /** The calls that get no answer in each life, so that the workflow is still running at its end. */
    private static final List<List<String>> UNANSWERED = List.of(List.of("a/two", "b/two"), List.of("b/two", "c/check"),
            List.of("d/two"), List.of(), List.of());

    @Inject
    MeterRegistry metrics;

    public static class Release implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "quarkus.flow.definitions.dir", RELEASES.get(RestartRun.life() - 1)));
            return settings;
        }
    }

    public static class Service implements QuarkusTestResourceLifecycleManager {
        private static volatile SlowService service;

        @Override
        public Map<String, String> start() {
            try {
                service = RestartRun.isFirstLife() ? new SlowService()
                        : new SlowService(Integer.parseInt(RestartRun.known().getProperty("port")));
                UNANSWERED.get(RestartRun.life() - 1).forEach(service::stopAnswering);
                return Map.of();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }

        @Override
        public void stop() {
            service.close();
        }
    }

    private final Properties known = known();

    private static Properties known() {
        try {
            return RestartRun.known();
        } catch (Exception lost) {
            throw new IllegalStateException(lost);
        }
    }

    private static ValidatableResponse request(String name, String version) throws Exception {
        return as("bob", TENANT, "oa.operate").body(Map.of("definitionId", "release-test/claim", "definitionVersion", version,
                "idempotencyKey", name, "input", Map.of("service", Service.service.address(name)))).post("/instances").then();
    }

    private void start(String name, String version) throws Exception {
        known.setProperty(name, request(name, version).statusCode(202).extract().path("id"));
    }

    private void completes(String name) throws Exception {
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty(name)), name);
    }

    /** The calls of this workflow in this life. */
    private static List<String> calls(String name) {
        return Service.service.requests().stream().filter(call -> call.startsWith(name + "/")).toList();
    }

    private void crash(String... untilCalled) throws Exception {
        for (String call : untilCalled) {
            until(call, () -> Service.service.requests().contains(call));
        }
        known.setProperty("port", Integer.toString(Service.service.port()));
        RestartRun.crash(known);
    }

    @Test
    void firstRelease() throws Exception {
        start("a", "1.0.0");
        start("b", "1.0.0");
        crash("a/two", "b/two");
    }

    /** Both versions run side by side, and each workflow keeps its own. */
    @Test
    void rollout() throws Exception {
        completes("a");
        assertEquals(List.of("a/two", "a/three"), calls("a"));
        start("c", "2.0.0");
        start("new-one", "2.0.0");
        start("old-one", "1.0.0");
        completes("new-one");
        completes("old-one");
        assertEquals(List.of("new-one/one", "new-one/check", "new-one/three"), calls("new-one"));
        assertEquals(List.of("old-one/one", "old-one/two", "old-one/three"), calls("old-one"));
        crash("b/two", "c/check");
    }

    /** The release has no second version. */
    @Test
    void rollback() throws Exception {
        completes("b");
        assertEquals(List.of("b/two", "b/three"), calls("b"));
        request("too-new", "2.0.0").statusCode(422);
        start("d", "1.0.0");
        staysAsItIs("c");
        crash("d/two");
    }

    /** The release has other content under the first version. */
    @Test
    void changed() throws Exception {
        completes("c");
        assertEquals(List.of("c/check", "c/three"), calls("c"));
        start("e", "1.0.0");
        completes("e");
        assertEquals(List.of("e/one", "e/two", "e/other"), calls("e"));
        staysAsItIs("d");
        crash();
    }

    @Test
    void corrected() throws Exception {
        completes("d");
        assertEquals(List.of("d/two", "d/three"), calls("d"));
        // The registry has the end a moment before the engine deletes its records.
        until("the end of all records", () -> count("task.running_definition") == 0);
        until("that no workflow is missing", () -> metrics.get("agentic.workflows.absent").gauge().value() == 0);
    }

    /** Several passes of the reconciler look at the workflow, and it neither goes on nor fails. */
    private void staysAsItIs(String name) throws Exception {
        String id = known.getProperty(name);
        until("the report about " + name, () -> count("task.repair_event where subject = ? and kind = 'instance.absent'", id) > 0);
        until("the metric", () -> metrics.get("agentic.workflows.absent").gauge().value() == 1);
        Thread.sleep(3_000);
        assertEquals(InstanceStatus.RUNNING, row(TENANT, id).status(), name);
        assertEquals(List.of(), calls(name));
    }
}
