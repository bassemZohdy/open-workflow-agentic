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
import org.junit.jupiter.params.provider.ValueSource;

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

    private double slowed() {
        return metrics.get("agentic.calls.slowed.services").gauge().value();
    }

    /** Runs a workflow that handles the error of its first call, and returns what it got. */
    private String caught(String order, SlowService other) throws Exception {
        String instance = start(tenant, "load-test/caught", Map.of("service", service.address(order), "other", other.address(order)));
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        return other.body(order + "/tell").replace(" ", "");
    }

    @Test
    void aServiceThatIsNotThereGetsOneCallAtATimeUntilItIsBack() throws Exception {
        int port = service.port();
        service.close();
        try (var other = new SlowService()) {
            for (int i = 0; i < 4; i++) {
                assertEquals("{\"status\":500,\"kind\":\"communication\"}", caught("a" + i, other));
            }
            assertEquals(0, slowed());
            caught("a4", other);
            assertEquals(1, slowed());

            service = new SlowService(port);
            List<String> instances = occupyOne();
            assertEquals(1, service.requests().size(), "the service gets one call, although it could have two");
            assertEquals(1, waiting());
            service.answer();
            for (String instance : instances) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            }
            assertEquals(0, slowed());
        }
    }

    /** Two workflows, one of which waits for the other. */
    private List<String> occupyOne() throws Exception {
        service.stopAnswering();
        List<String> instances = List.of(start("three-calls", "a"), start("three-calls", "b"));
        until("a call", () -> service.requests().size() == 1 && waiting() == 1);
        return instances;
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 502, 503, 504})
    void aServiceThatSaysItDoesNotWorkIsSlowedDown(int status) throws Exception {
        try (var other = new SlowService()) {
            for (int i = 0; i < 5; i++) {
                assertEquals(0, slowed());
                service.plan("a" + i + "/ask", new Answer(status, "application/json", "{}"));
                assertEquals("{\"status\":" + status + ",\"kind\":\"communication\"}", caught("a" + i, other));
            }
            assertEquals(1, slowed());
            assertEquals(InstanceStatus.COMPLETED, end(tenant, start("three-calls", "b")));
            assertEquals(0, slowed(), "it works again");
        }
    }

    @Test
    void anErrorOfTheRequestDoesNotSlowDownTheService() throws Exception {
        try (var other = new SlowService()) {
            for (int i = 0; i < 6; i++) {
                service.plan("a" + i + "/ask", new Answer(i % 2 == 0 ? 500 : 404, "application/json", "{}"));
                caught("a" + i, other);
            }
            assertEquals(0, slowed());
        }
    }

    @Test
    void aServiceIsLeftAloneForAsLongAsItSays() throws Exception {
        service.plan("a/ask", new Answer(429, "application/json", "{}"));
        service.planPause("a/ask", "3");
        try (var other = new SlowService()) {
            long asked = System.nanoTime();
            assertEquals("{\"status\":429,\"kind\":\"communication\"}", caught("a", other), "the error itself is not hidden");
            long begin = System.nanoTime();
            List<String> instances = List.of(start("three-calls", "b"), start("three-calls", "c"));
            until("the end of the pause", () -> service.requests().size() > 1);
            long now = System.nanoTime();
            assertTrue(now - asked > 3_000_000_000L, "too early: " + (now - asked));
            assertTrue(now - begin < 4_500_000_000L, "right after the pause, not only with the next sweep: " + (now - begin));
            for (String instance : instances) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            }
            assertEquals(7, service.requests().size());
        }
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
