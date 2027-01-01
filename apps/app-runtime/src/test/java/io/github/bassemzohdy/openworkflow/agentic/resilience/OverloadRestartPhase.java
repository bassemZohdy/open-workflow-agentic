package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** The two lives of the application for {@link OverloadRestartTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(OverloadRestartPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = OverloadRestartPhase.Service.class, restrictToAnnotatedClass = true)
class OverloadRestartPhase extends WorkflowApiSupport {

    static final int WORKFLOWS = 300;
    private static final String TENANT = "overload";
    private static final Duration PATIENCE = Duration.ofMinutes(2);

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    // As if there were so many workflows that the start does not wait for them.
                    "agentic.reconciler.restore-before-start", "PT0S"));
            return settings;
        }
    }

    /** Runs before the application does, which goes on with the workflows at once. In the second life it does not answer yet. */
    public static class Service implements QuarkusTestResourceLifecycleManager {
        private static volatile SlowService service;

        static SlowService service() {
            return service;
        }

        @Override
        public Map<String, String> start() {
            try {
                boolean first = RestartRun.isFirstLife();
                service = first ? new SlowService() : new SlowService(Integer.parseInt(RestartRun.known().getProperty("port")));
                if (!first) {
                    service.stopAnswering();
                }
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

    @Inject PersistenceCommitGate checkpoints;

    /** The service stops to answer after a while, so the workflows have come to different steps. */
    @Test
    void waitAndCrash() throws Exception {
        SlowService service = Service.service;
        try (var clients = Executors.newFixedThreadPool(20)) {
            clients.submit(() -> {
                until("some steps", () -> service.requests().size() > WORKFLOWS);
                service.stopAnswering();
                return null;
            });
            for (int i = 0; i < WORKFLOWS; i++) {
                Map<String, Object> request = Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                        "idempotencyKey", "order-" + i, "input", Map.of("service", service.address("order-" + i)));
                clients.submit(() -> {
                    while (as("bob", TENANT, "oa.operate").body(request).post("/instances").statusCode() == 503) {
                        Thread.sleep(100);
                    }
                    return null;
                });
            }
        }
        assertEquals(WORKFLOWS, count("task.instance where status in ('RUNNING', 'COMPLETED')"));
        // A start is answered when the engine has accepted the workflow. The first record of it, with the holder, comes later.
        // Without a record the next process starts the workflow anew, and this test is about those that go on.
        until("a holder for each", () -> count("task.instance where status = 'RUNNING' and holder is null") == 0);
        Properties known = new Properties();
        known.setProperty("port", Integer.toString(service.port()));
        known.setProperty("requests", String.join(" ", service.requests()));
        RestartRun.crash(known);
    }

    @Test
    void goOn() throws Exception {
        Properties known = RestartRun.known();
        long left = count("task.instance where status = 'RUNNING'");
        assertTrue(left > 100, "waiting: " + left);
        SlowService service = Service.service;
        until("the first calls", PATIENCE, () -> service.requests().size() == 20);
        // If the waiting workflows occupied all threads, there would be no answer before the one of the service. How long this
        // first request of a new process takes depends on the machine; OverloadTest measures one of a running process.
        assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                as("bob", TENANT, "oa.read").get("/q/health/ready").then().statusCode(200), "the application answers");
        assertEquals(20, service.requests().size());
        service.answer();
        until("the end of all", PATIENCE, () -> count("task.instance where status = 'COMPLETED'") == WORKFLOWS);
        assertEquals(left, count("task.repair_event where kind = 'takeover' and outcome = 'restored'"));
        List<String> now = service.requests();
        assertEquals(now.size(), new TreeSet<>(now).size(), "nothing twice in this process");
        var all = new TreeSet<>(now);
        List<String> before = List.of(known.getProperty("requests").split(" "));
        all.addAll(before);
        assertEquals(3 * WORKFLOWS, all.size(), "every step was done");
        // Only the calls that had no answer when the process stopped are made again.
        assertTrue(now.size() + before.size() - all.size() <= 20, now.size() + " + " + before.size());
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }
}
