package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.opentelemetry.api.common.AttributeKey.stringKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The two lives of the application for {@link TracingRestartTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(TracingRestartPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = OverloadRestartPhase.Service.class, restrictToAnnotatedClass = true)
class TracingRestartPhase extends WorkflowApiSupport {

    private static final String TENANT = "traced";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(Spans.SETTINGS);
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S"));
            // The call that the crash interrupts goes through the effect ledger, and the service knows a repeated request.
            Map.of("definition", "load-test/three-calls", "definition-version", "1.0.0", "position", "do/1/two",
                    "replay-window", "PT1H").forEach((key, value) -> settings.put("agentic.effects.calls.second." + key, value));
            return settings;
        }

        @Override
        public Set<Class<?>> getEnabledAlternatives() {
            return Set.of(Spans.class);
        }
    }

    private static Set<String> steps(List<SpanData> spans) {
        return spans.stream().map(span -> span.getAttributes().get(stringKey("oa.workflow.step"))).filter(step -> step != null)
                .collect(Collectors.toSet());
    }

    private static SpanData named(List<SpanData> spans, String name) {
        return spans.stream().filter(span -> span.getName().equals(name)).findFirst().orElseThrow();
    }

    /** The service answers the first call and not the second. */
    @Test
    void beginAndCrash() throws Exception {
        SlowService service = OverloadRestartPhase.Service.service();
        service.stopAnswering("order/two");
        String instance = start(TENANT, "load-test/three-calls", Map.of("service", service.address("order")));
        until("the second call", () -> service.requests().contains("order/two"));
        SpanData start = until("the start", () -> Spans.all().stream().filter(span -> span.getName().equals("oa.workflow.start"))
                .findFirst().orElse(null));
        until("the first step", () -> steps(Spans.of(start.getTraceId())).equals(Set.of("do/0/one")));
        Properties known = new Properties();
        known.setProperty("port", Integer.toString(service.port()));
        known.setProperty("instance", instance);
        known.setProperty("trace", start.getTraceId());
        known.setProperty("start", start.getSpanId());
        known.setProperty("began", Long.toString(start.getStartEpochNanos()));
        RestartRun.crash(known);
    }

    @Test
    void goOn() throws Exception {
        Properties known = RestartRun.known();
        OverloadRestartPhase.Service.service().answer();
        end(TENANT, known.getProperty("instance"));
        List<SpanData> spans = until("the end of the trace", () -> {
            List<SpanData> now = Spans.of(known.getProperty("trace"));
            return now.stream().anyMatch(span -> span.getName().equals("oa.workflow.run")) ? now : null;
        });
        assertEquals(Set.of("do/1/two", "do/2/three"), steps(spans), "what was done is not done again");
        for (SpanData span : spans) {
            if (span.getName().startsWith("oa.workflow.")) {
                assertEquals(known.getProperty("start"), span.getParentSpanId(), span.toString());
            }
        }
        // The repeated call belongs to its step, and so to the trace that began in the other process.
        SpanData two = spans.stream().filter(span -> "do/1/two".equals(span.getAttributes().get(stringKey("oa.workflow.step"))))
                .findFirst().orElseThrow();
        SpanData execute = named(spans, "oa.effect.execute");
        assertEquals(two.getSpanId(), execute.getParentSpanId());
        assertEquals("confirmed", execute.getAttributes().get(stringKey("oa.effect.outcome")));
        assertEquals(execute.getSpanId(), named(spans, "oa.effect.dispatch").getParentSpanId());
        SpanData run = spans.stream().filter(span -> span.getName().equals("oa.workflow.run")).findFirst().orElseThrow();
        long began = Long.parseLong(known.getProperty("began"));
        assertTrue(run.getStartEpochNanos() - began < 10_000_000_000L, "it began in the other process");
        assertTrue(run.getStartEpochNanos() < spans.getFirst().getStartEpochNanos());
    }
}
