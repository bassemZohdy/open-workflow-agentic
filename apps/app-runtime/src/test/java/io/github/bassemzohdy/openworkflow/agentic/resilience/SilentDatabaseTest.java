package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.IOException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** While no workflow runs, the database can be silent for a while. The same process goes on afterwards. */
@QuarkusTest
@TestProfile(SilentDatabaseTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = SilentDatabaseTest.Database.class, restrictToAnnotatedClass = true)
class SilentDatabaseTest extends WorkflowApiSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.datasource.jdbc.additional-jdbc-properties.loginTimeout", "2",
                    "quarkus.datasource.jdbc.additional-jdbc-properties.socketTimeout", "3",
                    // So that the work in the background asks with open connections, and some requests need new ones.
                    "quarkus.datasource.jdbc.initial-size", "12", "quarkus.datasource.jdbc.min-size", "12",
                    "agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S");
        }
    }

    /** A database of its own: the application would go on with the workflows that other tests have left. */
    public static class Database implements QuarkusTestResourceLifecycleManager {
        private static final String SERVER = setting("DB_URL", "jdbc:postgresql://localhost:5432/agentic")
                .replaceAll("/[^/]*$", "/");
        private static volatile Cable cable;
        private final String name = "owa_silent_" + UUID.randomUUID().toString().replace("-", "");

        private static String setting(String name, String otherwise) {
            return System.getenv().getOrDefault(name, otherwise);
        }

        private static void ask(String statement) throws SQLException {
            try (var admin = DriverManager.getConnection(SERVER + "postgres", setting("DB_USER", "postgres"),
                    setting("DB_PASSWORD", "postgres")); var question = admin.createStatement()) {
                question.execute(statement);
            }
        }

        @Override
        public Map<String, String> start() {
            try {
                ask("create database " + name);
                cable = new Cable(SERVER + name);
                return Map.of("quarkus.datasource.jdbc.url", cable.url());
            } catch (IOException | SQLException failed) {
                throw new IllegalStateException(failed);
            }
        }

        @Override
        public void stop() {
            try {
                cable.close();
                ask("drop database " + name + " with (force)");
            } catch (IOException | SQLException failed) {
                throw new IllegalStateException(failed);
            }
        }
    }

    @Inject PersistenceCommitGate checkpoints;

    @Test
    void theProcessGoesOnWhenTheDatabaseAnswersAgain() throws Exception {
        try (var service = new SlowService()) {
            assertEquals(202, start(service).statusCode());
            until("the end of the first workflow", () -> service.requests().size() == 3
                    && count("task.instance where tenant = 'silence' and status <> 'COMPLETED'") == 0);
            until("its last checkpoint", () -> checkpoints.status().inFlight() == 0);
            Thread.sleep(1_000);

            Database.cable.block();
            try (var clients = Executors.newFixedThreadPool(12)) {
                for (int i = 0; i < 12; i++) {
                    clients.submit(() -> start(service));
                }
                Thread.sleep(8_000);
                Database.cable.repair();
            }

            until("a start", Duration.ofSeconds(30), () -> start(service).statusCode() == 202);
            until("its calls", Duration.ofSeconds(30), () -> service.requests().size() >= 6);
            // The thread of the outbox had asked the database something as well.
            until("the work in the background", Duration.ofSeconds(30), () -> count("""
                    task.outbox where published_at is null
                       and aggregate_id in (select id from task.instance where tenant = 'silence')""") == 0);
            until("the reconciler", Duration.ofSeconds(30), () -> !isAskingTheDatabase("agentic-reconciler"));
        }
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
        assertEquals(200, given().get("/q/health/live").statusCode());
    }

    /** A healthy thread does so only for moments. */
    private static boolean isAskingTheDatabase(String name) {
        var threads = Thread.getAllStackTraces().entrySet().stream().filter(one -> one.getKey().getName().equals(name)).toList();
        assertFalse(threads.isEmpty(), name);
        return threads.stream().flatMap(one -> Arrays.stream(one.getValue()))
                .anyMatch(call -> call.getClassName().startsWith("org.postgresql."));
    }

    private static Response start(SlowService service) throws Exception {
        String order = "order-" + UUID.randomUUID();
        return as("bob", "silence", "oa.operate").body(Map.of("definitionId", "load-test/three-calls", "definitionVersion",
                "1.0.0", "idempotencyKey", order, "input", Map.of("service", service.address(order)))).post("/instances");
    }
}
