package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.github.bassemzohdy.openworkflow.agentic.testkit.acceptance.Acceptance;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** More work than the application can do at once, and a service that does not answer, with the settings that are delivered. */
@QuarkusTest
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class OverloadTest extends WorkflowApiSupport {

    /** More than the application has threads. */
    private static final int WORKFLOWS = 300;

    @Inject PersistenceCommitGate checkpoints;

    /** The answer within two seconds. A health check that takes longer has failed. */
    private static int status(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + RestAssured.port + path))
                .timeout(Duration.ofSeconds(2)).build(), BodyHandlers.discarding()).statusCode();
    }

    @Test
    @Acceptance(value = "T17", requirements = {"M07", "M28"})
    void aBurstAgainstAServiceThatDoesNotAnswerLosesNothingAndRepeatsNothing() throws Exception {
        String tenant = "overload-" + id();
        var refused = new AtomicInteger();
        try (var service = new SlowService(); var other = new SlowService(); var http = HttpClient.newHttpClient();
             var clients = Executors.newFixedThreadPool(20)) {
            service.stopAnswering();
            List<Callable<String>> starts = new ArrayList<>();
            for (int i = 0; i < WORKFLOWS; i++) {
                Map<String, Object> request = Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                        "idempotencyKey", "order-" + i, "input", Map.of("service", service.address("order-" + i)));
                starts.add(() -> {
                    for (;;) { // As the API asks for: the same key again, until it is accepted.
                        var answer = as("bob", tenant, "oa.operate").body(request).post("/instances");
                        if (answer.statusCode() == 503) {
                            refused.incrementAndGet();
                        } else if (answer.statusCode() != 429) { // So many requests of one caller are too many as well.
                            return answer.then().statusCode(202).extract().path("id");
                        }
                        Thread.sleep(100);
                    }
                });
            }
            List<String> accepted = new ArrayList<>();
            for (Future<String> start : clients.invokeAll(starts)) {
                accepted.add(start.get());
            }
            assertTrue(refused.get() > 0, "the application says when it cannot take more");

            assertEquals(200, status(http, "/q/health/ready"));
            assertEquals(200, status(http, "/q/health/live"));
            assertEquals(20, service.requests().size(), "so many threads can wait for one service");
            assertEquals(InstanceStatus.COMPLETED, end(tenant, start(tenant, "load-test/three-calls",
                    Map.of("service", other.address("other")))), "the others go on");

            service.answer();
            for (String instance : accepted) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            }
            assertEquals(WORKFLOWS + 1, count("task.instance where tenant = ?", tenant), "each order has one workflow");
            assertEquals(3 * WORKFLOWS, service.requests().size());
            assertEquals(3 * WORKFLOWS, new TreeSet<>(service.requests()).size(), "each step was done once");
            for (int i = 0; i < WORKFLOWS; i++) {
                String order = "order-" + i + "/";
                assertEquals(List.of(order + "one", order + "two", order + "three"),
                        service.requests().stream().filter(request -> request.startsWith(order)).toList());
            }
            assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
        }
    }
}
