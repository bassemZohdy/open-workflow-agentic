package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.resilience.ServiceCalls;
import io.github.bassemzohdy.openworkflow.agentic.resilience.SlowService.Answer;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Calls that wait for their turn, and answers that are not JSON. */
@QuarkusTest
@TestProfile(ServiceCallsTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class ServiceCallsTest extends WorkflowApiSupport {

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("agentic.calls.max-concurrent-per-service", "2", "agentic.calls.max-concurrent", "3",
                    "agentic.calls.max-waiting", "2");
        }
    }

    @Inject MeterRegistry metrics;
    @Inject ServiceCalls calls;

    private final String tenant = "calls-" + id();
    private SlowService service;

    @BeforeEach
    void open() throws Exception {
        service = new SlowService();
    }

    @AfterEach
    void close() throws Exception {
        service.close();
        until("no call is left", () -> running() == 0 && waiting() == 0);
    }

    private double running() {
        return metrics.get("agentic.calls.running").gauge().value();
    }

    private double waiting() {
        return metrics.get("agentic.calls.waiting").gauge().value();
    }

    private String start(String definition, String order) throws Exception {
        return start(tenant, "load-test/" + definition, Map.of("service", service.address(order)));
    }

    private String impatient(String order, SlowService other) throws Exception {
        return start(tenant, "load-test/impatient", Map.of("service", service.address(order), "other", other.address(order)));
    }

    /** Two workflows that occupy the service. */
    private List<String> occupy() throws Exception {
        service.stopAnswering();
        List<String> instances = new ArrayList<>(List.of(start("three-calls", "a"), start("three-calls", "b")));
        until("both calls", () -> service.requests().size() == 2);
        return instances;
    }

    @Test
    void withTooManyWaitingCallsNoWorkflowIsStartedAndTheOthersGoOn() throws Exception {
        double before = metrics.get("agentic.calls.refused.starts").counter().count();
        List<String> instances = occupy();
        instances.add(start("three-calls", "c"));
        until("it waits", () -> waiting() == 1);
        instances.add(start("three-calls", "d"));
        until("it waits as well", () -> waiting() == 2);

        Map<String, Object> request = Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                "idempotencyKey", "late", "input", Map.of("service", service.address("e")));
        as("bob", tenant, "oa.operate").body(request).post("/instances").then().statusCode(503);
        assertEquals(0, count("task.instance where tenant = ? and idempotency_key = 'late'", tenant));
        assertEquals(before + 1, metrics.get("agentic.calls.refused.starts").counter().count());
        assertEquals(2, service.requests().size());
        assertEquals(2, running());

        service.answer();
        for (String instance : instances) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        }
        assertEquals(12, service.requests().size());
        instances.add(as("bob", tenant, "oa.operate").body(request).post("/instances").then().statusCode(202).extract().path("id"));
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instances.getLast()));
    }

    @Test
    void theCallOfACancelledWorkflowIsNotMade() throws Exception {
        List<String> instances = occupy();
        String cancelled = start("three-calls", "c");
        until("it waits", () -> waiting() == 1);
        cancelWorkflow(tenant, cancelled).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, cancelled));
        until("its place in the queue is free, although nobody has answered", () -> waiting() == 0);
        assertEquals(2, running());
        service.answer();
        for (String instance : instances) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        }
        assertEquals(List.of(), service.requests().stream().filter(request -> request.startsWith("c/")).toList());
    }

    /** Then the service has done nothing, but the workflow cannot know that. */
    @Test
    void aCallWhoseTimeIsOverBeforeItsTurnIsNotMade() throws Exception {
        List<String> instances = occupy();
        try (var other = new SlowService()) {
            other.stopAnswering();
            String late = impatient("c", other);
            until("the workflow has gone on, and has not ended", () -> other.requests().equals(List.of("c/instead")));
            assertEquals(1, waiting());
            service.answer();
            for (String instance : instances) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            }
            until("the others are done", () -> running() == 1 && waiting() == 0);
            other.answer();
            assertEquals(InstanceStatus.COMPLETED, end(tenant, late));
        }
        assertEquals(List.of(), service.requests().stream().filter(request -> request.startsWith("c/")).toList());
    }

    /** The engine goes on without the answer, but the thread is still there. */
    @Test
    void aCallKeepsItsPlaceUntilTheServiceHasAnswered() throws Exception {
        service.stopAnswering();
        try (var other = new SlowService()) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant, impatient("a", other)));
            assertEquals(InstanceStatus.COMPLETED, end(tenant, impatient("b", other)));
        }
        assertEquals(List.of("a/ask", "b/ask"), service.requests());
        assertEquals(2, running());
        start("three-calls", "c");
        until("it waits", () -> waiting() == 1);
        assertEquals(2, service.requests().size());
    }

    /** What {@link #close} looks at: its place is free again. */
    @Test
    void aCallThatCannotBeMadeKeepsNoPlace() throws Exception {
        for (String address : List.of("no address/", "ftp://localhost/")) {
            assertEquals(InstanceStatus.FAILED, end(tenant, start(tenant, "load-test/three-calls", Map.of("service", address))));
        }
    }

    @Test
    void anotherServiceIsNotHeldUp() throws Exception {
        List<String> instances = occupy();
        instances.add(start("three-calls", "c"));
        until("it waits", () -> waiting() == 1);
        try (var other = new SlowService()) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant, start(tenant, "load-test/three-calls",
                    Map.of("service", other.address("d")))));
            assertEquals(3, other.requests().size());
        }
        assertEquals(2, service.requests().size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
            "204 | none | '' | null",
            "200 | none | '' | null",
            "202 | application/json | '' | null",
            "200 | text/plain;charset=UTF-8 | 'It''s \"done\" é' | \"It's \\\"done\\\" é\"",
            "200 | text/plain;charset=ISO-8859-1 | é | \"é\"",
            "200 | text/plain;charset=none | é | \"é\"",
            "200 | text/html | <p>ok</p> | \"<p>ok</p>\"",
            "201 | application/json | '{\"number\": 7}' | {\"number\":7}",
            "200 | application/problem+json | '[1]' | [1]"})
    void aServiceMayAnswerWithNothingOrWithText(int status, String type, String body, String result) throws Exception {
        service.plan("a/ask", new Answer(status, type, body));
        assertEquals(InstanceStatus.COMPLETED, end(tenant, start("ask", "a")));
        var json = new ObjectMapper();
        assertEquals(json.readTree("{\"got\":" + result + "}"), json.readTree(service.body("a/tell")));
        assertEquals(List.of("a/ask", "a/tell"), service.requests());
    }

    /** Filters change only the answers of a service that has succeeded. */
    @Test
    void anErrorWithoutContentStaysAnError() throws Exception {
        service.plan("a/ask", new Answer(503, null, ""));
        assertEquals(InstanceStatus.COMPLETED, end(tenant, start("caught", "a")));
        assertEquals("{\"status\":503,\"kind\":\"communication\"}", service.body("a/tell").replace(" ", ""));
    }

    @Test
    void theLimitsCanBeWatched() {
        String all = given().get("/q/metrics").then().statusCode(200).extract().asString();
        for (String name : List.of("agentic_calls_running", "agentic_calls_waiting", "agentic_calls_waited_seconds_count",
                "agentic_calls_refused_starts_total")) {
            assertTrue(all.contains(name), name);
        }
        assertTrue(!calls.refusesNewWork());
    }
}
