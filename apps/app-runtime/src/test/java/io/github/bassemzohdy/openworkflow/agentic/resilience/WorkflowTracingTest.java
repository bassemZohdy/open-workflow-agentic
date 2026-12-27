package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.ServerSocket;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The trace of a workflow, as the application would send it to a collector. */
@QuarkusTest
@TestProfile(WorkflowTracingTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class WorkflowTracingTest extends WorkflowApiSupport {

    private static final int TRUSTED = freePort();

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(Spans.SETTINGS);
            settings.put("agentic.calls.send-traceparent-to", "http://localhost:" + TRUSTED);
            Map.of("definition", "load-test/three-calls", "definition-version", "1.0.0", "position", "do/2/three")
                    .forEach((key, value) -> settings.put("agentic.effects.calls.third." + key, value));
            return settings;
        }

        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(Spans.class);
        }
    }

    private final String tenant = "traced-" + id();

    @Inject
    OpenTelemetry telemetry;

    private static int freePort() {
        String known = System.getProperty("test.traced.port"); // The profile and the test are loaded by different class loaders.
        if (known != null) {
            return Integer.parseInt(known);
        }
        try (var socket = new ServerSocket(0)) {
            System.setProperty("test.traced.port", Integer.toString(socket.getLocalPort()));
            return socket.getLocalPort();
        } catch (java.io.IOException none) {
            throw new java.io.UncheckedIOException(none);
        }
    }

    private static String attribute(SpanData span, String name) {
        return span.getAttributes().get(stringKey(name));
    }

    /** The spans of a workflow that has ended. */
    private static List<SpanData> spans(String instance) throws Exception {
        SpanData run = until("the last span", () -> Spans.all().stream().filter(span -> span.getName().equals("oa.workflow.run")
                && instance.equals(attribute(span, "oa.workflow.instance"))).findFirst().orElse(null));
        return Spans.of(run.getTraceId());
    }

    private static SpanData step(List<SpanData> spans, String position) {
        List<SpanData> found = spans.stream().filter(span -> position.equals(attribute(span, "oa.workflow.step"))).toList();
        assertEquals(1, found.size(), position + " in " + spans);
        return found.getFirst();
    }

    private static SpanData named(List<SpanData> spans, String name) {
        List<SpanData> found = spans.stream().filter(span -> span.getName().equals(name)).toList();
        assertEquals(1, found.size(), name + " in " + spans);
        return found.getFirst();
    }

    @Test
    void theTraceShowsTheStartTheStepsAndTheEndButNoData() throws Exception {
        String correlation = "correlation-" + id();
        try (var failing = new SlowService(); var trusted = new SlowService(TRUSTED)) {
            failing.plan("secret-order/ask", new SlowService.Answer(404, "application/json", "{\"secret\":\"secret-answer\"}"));
            String instance = as("bob", tenant, "oa.operate").header("X-Correlation-ID", correlation)
                    .body(Map.of("definitionId", "load-test/caught", "definitionVersion", "1.0.0", "idempotencyKey", "secret-key",
                            "input", Map.of("service", failing.address("secret-order"), "other", trusted.address("secret-other"))))
                    .post("/instances").then().statusCode(202).extract().path("id");
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));

            List<SpanData> spans = spans(instance);
            SpanData start = named(spans, "oa.workflow.start");
            assertEquals(SpanId.getInvalid(), start.getParentSpanId());
            SpanData run = named(spans, "oa.workflow.run");
            assertEquals(start.getSpanId(), run.getParentSpanId());
            assertEquals("completed", attribute(run, "oa.workflow.outcome"));
            assertTrue(run.getStartEpochNanos() <= step(spans, "do/0/attempt/try").getStartEpochNanos());

            SpanData attempt = step(spans, "do/0/attempt/try");
            assertEquals(start.getSpanId(), attempt.getParentSpanId());
            assertEquals("completed", attribute(attempt, "oa.workflow.outcome"));
            SpanData ask = step(spans, "do/0/attempt/try/0/ask");
            assertEquals(attempt.getSpanId(), ask.getParentSpanId());
            assertEquals("failed", attribute(ask, "oa.workflow.outcome"));
            assertEquals("communication", attribute(ask, "oa.workflow.error"));
            assertEquals(StatusCode.ERROR, ask.getStatus().getStatusCode());
            SpanData tell = step(spans, "do/0/attempt/catch/do/0/tell");
            assertEquals(attempt.getSpanId(), tell.getParentSpanId());

            for (SpanData span : List.of(run, attempt, ask, tell)) {
                assertEquals(instance, attribute(span, "oa.workflow.instance"));
                assertEquals(correlation, attribute(span, "oa.correlation.id"));
                assertEquals("load-test/caught", attribute(span, "oa.workflow.definition"));
            }
            for (SpanData span : spans) {
                String text = span.toString();
                assertFalse(text.contains("secret") || text.contains(tenant) || text.contains("bob"), text);
            }
            assertEquals("00-" + tell.getTraceId() + "-" + tell.getSpanId() + "-01", trusted.traceparent("secret-other/tell"));
            assertEquals("00-" + start.getTraceId() + "-" + start.getSpanId() + "-01", stored(instance));
            assertNull(failing.traceparent("secret-order/ask"), "only named services get it");
        }
    }

    /** Repeated, because the threads of two steps can come in each other's way, and that is rare. */
    @RepeatedTest(40)
    void anEffectBelongsToItsStep() throws Exception {
        try (var service = new SlowService()) {
            String instance = start(tenant, "load-test/three-calls", Map.of("service", service.address("a")));
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            List<SpanData> spans = spans(instance);
            SpanData execute = named(spans, "oa.effect.execute");
            assertEquals(step(spans, "do/2/three").getSpanId(), execute.getParentSpanId());
            assertEquals(execute.getSpanId(), named(spans, "oa.effect.dispatch").getParentSpanId());
        }
    }

    /** Such a reader makes each stop of the process wait for five seconds, even if it has nothing to send. */
    @Test
    void openTelemetryDoesNotPrepareToSendMetrics() {
        String metrics = telemetry.toString().replaceAll("(?s).*meterProvider=", "");
        assertTrue(metrics.startsWith("SdkMeterProvider{"), metrics);
        assertFalse(metrics.contains("PeriodicMetricReader"), metrics);
    }

    private String stored(String instance) throws Exception {
        try (var connection = dataSource.getConnection(); var select = connection.prepareStatement(
                "select traceparent from task.instance_trace where instance_id = ?")) {
            select.setString(1, instance);
            try (var row = select.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        }
    }

    @Test
    void aWorkflowThatFailsEndsItsTrace() throws Exception {
        try (var service = new SlowService()) {
            service.plan("a/two", new SlowService.Answer(500, "application/json", "{}"));
            String failed = start(tenant, "load-test/three-calls", Map.of("service", service.address("a")));
            assertEquals(InstanceStatus.FAILED, end(tenant, failed));
            List<SpanData> spans = spans(failed);
            assertEquals("failed", attribute(named(spans, "oa.workflow.run"), "oa.workflow.outcome"));
            assertEquals("communication", attribute(named(spans, "oa.workflow.run"), "oa.workflow.error"));
            assertEquals("completed", attribute(step(spans, "do/0/one"), "oa.workflow.outcome"));
            assertEquals("failed", attribute(step(spans, "do/1/two"), "oa.workflow.outcome"));
            assertEquals(4, spans.size(), spans.toString());

        }
    }

    @ParameterizedTest
    @CsvSource({"three-calls, one", "patient, ask"})
    void aWorkflowThatIsCancelledEndsItsTrace(String definition, String step) throws Exception {
        try (var service = new SlowService()) {
            service.stopAnswering();
            String instance = start(tenant, "load-test/" + definition, Map.of("service", service.address("b")));
            until("the call", () -> service.requests().contains("b/" + step));
            cancelWorkflow(tenant, instance);
            service.answer();
            assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
            List<SpanData> spans = spans(instance);
            assertEquals("cancelled", attribute(named(spans, "oa.workflow.run"), "oa.workflow.outcome"));
            assertNotEquals("completed", attribute(step(spans, "do/0/" + step), "oa.workflow.outcome"));
        }
    }
}
