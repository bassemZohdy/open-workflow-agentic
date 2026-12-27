package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agroal.api.AgroalDataSource;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A pool of eight connections. Four calls of a service that nobody may ask twice can hold half of them. */
@QuarkusTest
@TestProfile(SharedPoolTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class SharedPoolTest extends WorkflowApiSupport {

    private static final int CONNECTIONS = 8;
    private static final int WORKFLOWS = 60;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String call = "agentic.effects.calls.one.";
            return Map.of("quarkus.datasource.jdbc.max-size", String.valueOf(CONNECTIONS),
                    "quarkus.datasource.jdbc.acquisition-timeout", "10S", "agentic.lifecycle.max-concurrent-starts", "4",
                    call + "definition", "load-test/three-calls",
                    call + "definition-version", "1.0.0", call + "position", "do/0/one", call + "replay-window", "PT0S",
                    call + "max-concurrent", "4");
        }
    }

    @Inject AgroalDataSource pool;
    @Inject PersistenceCommitGate checkpoints;

    private final String tenant = "pool-" + id();

    @AfterEach
    void theProcessStillWorks() {
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    private String start(SlowService service, String order) throws Exception {
        for (;;) { // As the API asks for: the same key again, until it is accepted.
            var answer = as("bob", tenant, "oa.operate").body(Map.of("definitionId", "load-test/three-calls",
                    "definitionVersion", "1.0.0", "idempotencyKey", order, "input", Map.of("service", service.address(order))))
                    .post("/instances");
            if (answer.statusCode() != 503 && answer.statusCode() != 429) {
                return answer.then().statusCode(202).extract().path("id");
            }
            assertTrue(checkpoints.status().healthy(), "a full pool must not stop the process");
            assertTrue(answer.statusCode() == 429 || answer.asString().contains("start capacity is full"),
                    "refused because of the connections: " + answer.asString());
            Thread.sleep(100);
        }
    }

    @Test
    @Timeout(120)
    void callsAndStartsDoNotTakeAllConnections() throws Exception {
        try (var service = new SlowService(); var clients = Executors.newFixedThreadPool(20)) {
            service.stopAnswering();
            List<Callable<String>> starts = new ArrayList<>();
            for (int i = 0; i < WORKFLOWS; i++) {
                String order = "order-" + i;
                starts.add(() -> start(service, order));
            }
            List<String> accepted = new ArrayList<>();
            for (Future<String> start : clients.invokeAll(starts)) {
                accepted.add(start.get());
            }
            until("four calls", () -> service.requests().size() == 4);
            service.answer();
            for (String instance : accepted) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            }
            assertEquals(3 * WORKFLOWS, service.requests().size());
            assertEquals(3 * WORKFLOWS, new HashSet<>(service.requests()).size(), "each step was done once");
        }
    }

    /** For longer than the pool lets anybody wait. Nothing is lost, so nobody has to start the process again. */
    @Test
    @Timeout(120)
    void aCheckpointWaitsForAConnection() throws Exception {
        List<Connection> all = new ArrayList<>();
        try (var service = new SlowService()) {
            String first = start(service, "before");
            assertEquals(InstanceStatus.COMPLETED, end(tenant, first));
            // The first call holds a connection while it waits. The second one does not go through the ledger.
            service.stopAnswering("during/two");
            String instance = start(service, "during");
            until("the second call", () -> service.requests().contains("during/two"));
            while (all.size() < CONNECTIONS) {
                all.add(pool.getConnection());
            }
            service.answer();
            TimeUnit.SECONDS.sleep(12);
            assertTrue(checkpoints.status().healthy(), "the checkpoint of the second call still waits");
            for (Connection connection : all) {
                connection.close();
            }
            all.clear();
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            assertEquals(List.of("during/one", "during/two", "during/three"),
                    service.requests().stream().filter(request -> request.startsWith("during/")).toList());
        } finally {
            for (Connection connection : all) {
                connection.close();
            }
        }
    }
}
