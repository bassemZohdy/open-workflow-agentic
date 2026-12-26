package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What an operator finds in the JSON log about a workflow, with the settings for production. */
@QuarkusTest
@TestProfile(WorkflowLogTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class WorkflowLogTest extends WorkflowApiSupport {

    private static final Path FILE = Path.of("target", "workflow-log-test.json");

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(Spans.SETTINGS);
            settings.putAll(Map.of("quarkus.log.file.enabled", "true", "quarkus.log.file.path", FILE.toString(),
                    "quarkus.log.file.json.enabled", "true",
                    "quarkus.flow.tracing.enabled", "false"));
            return settings;
        }

        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(Spans.class);
        }
    }

    private final String tenant = "logged-" + id();

    private static List<JsonNode> all() throws IOException {
        List<JsonNode> lines = new ArrayList<>();
        for (String line : Files.readAllLines(FILE)) {
            lines.add(new ObjectMapper().readTree(line));
        }
        return lines;
    }

    /** What the log says about the course of this workflow. */
    private static List<JsonNode> lines(String instance) throws IOException {
        return all().stream().filter(line -> instance.equals(line.path("mdc").path("oa.instance").asText())
                && line.path("loggerName").asText().endsWith(".WorkflowLog")).toList();
    }

    private static List<JsonNode> untilLast(String instance, String end) throws Exception {
        return until("the last line", () -> {
            List<JsonNode> lines = lines(instance);
            return !lines.isEmpty() && lines.getLast().path("message").asText().endsWith(end) ? lines : null;
        });
    }

    private String startWith(String correlation, String definition, Map<String, Object> input) throws Exception {
        return as("bob", tenant, "oa.operate").header("X-Correlation-ID", correlation)
                .body(Map.of("definitionId", definition, "definitionVersion", "1.0.0", "idempotencyKey", "secret-key", "input", input))
                .post("/instances").then().statusCode(202).extract().path("id");
    }

    private static List<String> values(List<JsonNode> lines, String field) {
        return lines.stream().map(line -> line.path("mdc").path(field).asText("-")).toList();
    }

    @Test
    void theLogSaysWhatHappenedToWhichWorkflowButNoData() throws Exception {
        String correlation = "correlation-" + id();
        try (var service = new SlowService()) {
            service.plan("secret-order/ask", new SlowService.Answer(404, "application/json", "{\"secret\":\"secret-answer\"}"));
            String instance = startWith(correlation, "load-test/caught",
                    Map.of("service", service.address("secret-order"), "other", service.address("secret-other")));
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));

            List<JsonNode> lines = untilLast(instance, "has completed");
            assertEquals(List.of("starting", "failed", "completed"), values(lines, "oa.outcome"));
            assertEquals(List.of("-", "do/0/attempt/try/0/ask", "-"), values(lines, "oa.step"));
            assertEquals(List.of("-", "communication", "-"), values(lines, "oa.error"));
            assertEquals(List.of("INFO", "INFO", "INFO"), lines.stream().map(line -> line.path("level").asText()).toList());
            for (JsonNode line : lines) {
                assertEquals(correlation, line.path("mdc").path("correlationId").asText());
                assertEquals("load-test/caught", line.path("mdc").path("oa.definition").asText());
                assertTrue(line.path("message").asText().contains(instance), line.toString());
            }
            assertEquals(1, values(lines, "oa.engine-instance").stream().distinct().count());
            var spans = Spans.all().stream().filter(span -> instance.equals(span.getAttributes()
                    .get(io.opentelemetry.api.common.AttributeKey.stringKey("oa.workflow.instance")))).toList();
            assertEquals(spans.getFirst().getTraceId(), lines.getLast().path("mdc").path("traceId").asText());
        }
        assertFalse(Files.readString(FILE).contains("secret"), "no data anywhere in the log");
    }

    @ParameterizedTest
    @CsvSource({"three-calls, two, do/1/two", "grouped, ask, do/0/group/do/0/ask"})
    void aFailedWorkflowSaysWhereAndWhy(String definition, String call, String step) throws Exception {
        try (var service = new SlowService()) {
            service.plan("secret-a/" + call, new SlowService.Answer(500, "application/json", "{\"secret\":\"secret-answer\"}"));
            String instance = startWith("correlation-" + id(), "load-test/" + definition,
                    Map.of("service", service.address("secret-a")));
            assertEquals(InstanceStatus.FAILED, end(tenant, instance));
            List<JsonNode> lines = until("the last line", () -> {
                List<JsonNode> now = lines(instance);
                return now.isEmpty() || !"WARN".equals(now.getLast().path("level").asText()) ? null : now;
            });
            assertEquals(List.of("-", step, "-"), values(lines, "oa.step"));
            assertTrue(lines.getLast().path("message").asText().contains("communication, status 500"), lines.getLast().toString());
        }
        assertFalse(Files.readString(FILE).contains("secret"), "no data anywhere in the log");
    }

    /** The answer comes when the step is over, in a thread that knows nothing about the workflow. */
    @Test
    void otherLinesHaveTheirWorkflowAsAFieldToo() throws Exception {
        try (var service = new SlowService(); var other = new SlowService()) {
            service.stopAnswering();
            String instance = startWith("correlation-" + id(), "load-test/impatient",
                    Map.of("service", service.address("late"), "other", other.address("other")));
            assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
            String engine = values(untilLast(instance, "has completed"), "oa.engine-instance").getFirst();
            service.answer();

            JsonNode late = until("the late answer", () -> all().stream().filter(line ->
                    line.path("message").asText().contains(engine + ": step do/0/attempt/try/0/ask has ended, but")).findFirst().orElse(null));
            assertEquals(engine, late.path("mdc").path("oa.engine-instance").asText());
            assertEquals("do/0/attempt/try/0/ask", late.path("mdc").path("oa.step").asText());

            List<JsonNode> without = all().stream().filter(line -> line.path("loggerName").asText().startsWith("io.github.bassemzohdy"))
                    .filter(line -> line.path("message").asText().contains(instance) && !line.path("mdc").has("oa.instance")
                            || line.path("message").asText().contains(engine) && !line.path("mdc").has("oa.engine-instance")).toList();
            assertEquals(List.of(), without);
        }
    }

    @Test
    void theNextLineOfAThreadDoesNotGetTheWorkflowOfTheLastOne() {
        MDC.put("oa.instance", "outside");
        try {
            WorkflowLog.about("a", "do/0/ask", () -> {
                assertEquals("a", MDC.get("oa.instance"));
                assertEquals("do/0/ask", MDC.get("oa.step"));
                WorkflowLog.aboutEngine("b", null, () -> assertEquals("b", MDC.get("oa.engine-instance")));
                assertNull(MDC.get("oa.engine-instance"));
            });
            assertEquals("outside", MDC.get("oa.instance"));
            assertNull(MDC.get("oa.step"));
        } finally {
            MDC.remove("oa.instance");
        }
    }

    @Test
    void aCancelledWorkflowIsNotAFailure() throws Exception {
        try (var service = new SlowService()) {
            service.stopAnswering();
            String instance = startWith("correlation-" + id(), "load-test/patient", Map.of("service", service.address("b")));
            until("the call", () -> service.requests().contains("b/ask"));
            cancelWorkflow(tenant, instance);
            service.answer();
            assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
            assertEquals(List.of("starting", "cancelled"), values(untilLast(instance, "was cancelled"), "oa.outcome"));
        }
    }
}
