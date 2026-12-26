package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** The two lives of the application for {@link DatabaseOutageTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(DatabaseOutagePhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = DatabaseOutagePhase.Outside.class, restrictToAnnotatedClass = true)
class DatabaseOutagePhase extends WorkflowApiSupport {

    static final int WORKFLOWS = 60;
    private static final String TENANT = "outage";
    private static final Duration PATIENCE = Duration.ofMinutes(2);

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.remove("quarkus.datasource.jdbc.url"); // It comes from the cable.
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "agentic.effects.calls.two.definition", "load-test/three-calls",
                    "agentic.effects.calls.two.definition-version", "1.0.0",
                    "agentic.effects.calls.two.position", "do/1/two",
                    "agentic.effects.calls.two.replay-window", "PT1H"));
            return settings;
        }
    }

    /** The database and the service. They run before the application does. */
    public static class Outside implements QuarkusTestResourceLifecycleManager {
        private static volatile SlowService service;
        private static volatile Cable cable;

        @Override
        public Map<String, String> start() {
            try {
                cable = new Cable(RestartRun.settings().get("quarkus.datasource.jdbc.url"));
                service = RestartRun.isFirstLife() ? new SlowService()
                        : new SlowService(Integer.parseInt(RestartRun.known().getProperty("port")));
                return Map.of("quarkus.datasource.jdbc.url", cable.url());
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }

        @Override
        public void stop() {
            try {
                service.close();
                cable.close();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }
    }

    @Inject PersistenceCommitGate checkpoints;

    private static void startAll(int from, int to) {
        try (var clients = Executors.newFixedThreadPool(10)) {
            for (int i = from; i < to; i++) {
                Map<String, Object> request = Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                        "idempotencyKey", "order-" + i, "input", Map.of("service", Outside.service.address("order-" + i)));
                clients.submit(() -> {
                    while (as("bob", TENANT, "oa.operate").body(request).post("/instances").statusCode() == 503) {
                        Thread.sleep(100);
                    }
                    return null;
                });
            }
        }
    }

    private static long requests(String what) {
        return Outside.service.requests().stream().filter(request -> request.endsWith("/" + what)).count();
    }

    private static int health(String what) {
        return given().get("/q/health/" + what).statusCode();
    }

    /** A new process could not work either. Platforms wait only about a second for the answer. */
    private static void staysAlive() throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            long begin = System.nanoTime();
            var live = given().get("/q/health/live");
            long millis = (System.nanoTime() - begin) / 1_000_000;
            assertEquals(200, live.statusCode());
            assertTrue(live.asString().contains("needed when the database works again"), live.asString());
            assertTrue(millis < 1_000, millis + " ms");
            Thread.sleep(200);
        }
    }

    private static int tryToStart() throws Exception {
        return as("bob", TENANT, "oa.operate").body(Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                "idempotencyKey", "late", "input", Map.of("service", Outside.service.address("late"))))
                .post("/instances").statusCode();
    }

    @Test
    void loseTheDatabase() throws Exception {
        SlowService service = Outside.service;
        startAll(0, WORKFLOWS / 2);
        until("the first calls", () -> requests("two") > 5);
        service.stopAnswering();
        startAll(WORKFLOWS / 2, WORKFLOWS);
        until("calls of both kinds", () -> requests("one") > WORKFLOWS / 2 && requests("two") > 6);
        assertEquals(200, health("ready"));

        Outside.cable.cut();
        service.answer(); // Nobody can record these answers.
        until("the lost checkpoint", PATIENCE, () -> !checkpoints.status().healthy());
        assertEquals(503, health("ready"));
        staysAlive();
        assertEquals(503, tryToStart());

        // Now it is there, but silent.
        Outside.cable.repair();
        Outside.cable.block();
        staysAlive();

        Outside.cable.repair();
        until("the request for a new process", () -> health("live") == 503);
        assertEquals(503, health("ready"));
        assertEquals(503, tryToStart());
        assertEquals(WORKFLOWS, count("task.instance"));
        Properties known = new Properties();
        known.setProperty("port", Integer.toString(service.port()));
        known.setProperty("requests", String.join(" ", service.requests()));
        known.setProperty("keys", String.join(" ", service.keys()));
        RestartRun.crash(known);
    }

    @Test
    void goOn() throws Exception {
        Properties known = RestartRun.known();
        until("the end of all", PATIENCE, () -> count("task.instance where status = 'COMPLETED'") == WORKFLOWS);
        List<String> before = List.of(known.getProperty("requests").split(" "));
        var all = new TreeSet<>(Outside.service.requests());
        all.addAll(before);
        assertEquals(3 * WORKFLOWS, all.size(), "every step was done");
        assertFalse(all.stream().anyMatch(request -> request.startsWith("late/")));
        var keys = new TreeSet<>(Outside.service.keys());
        keys.addAll(List.of(known.getProperty("keys").split(" ")));
        assertEquals(WORKFLOWS, keys.size(), "one key for each approved call, however often it was made");
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
        assertEquals(200, health("ready"));
        assertEquals(200, health("live"));
    }
}
