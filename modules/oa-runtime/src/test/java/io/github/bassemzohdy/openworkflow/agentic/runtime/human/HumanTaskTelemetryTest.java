package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** One counter and one span for each piece of human task work, with fixed names only and no effect on the work. */
class HumanTaskTelemetryTest {

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final OpenTelemetrySdk tracing = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(spans)).build()).build();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final HumanTaskTelemetry telemetry = new HumanTaskTelemetry(metrics, tracing);

    private Map<String, Double> counted() {
        return metrics.getMeters().stream().collect(Collectors.toMap(
                meter -> meter.getId().getName() + meter.getId().getTags().stream().map(tag -> " " + tag.getKey() + "="
                        + tag.getValue()).collect(Collectors.joining()), meter -> ((Counter) meter).count()));
    }

    private static String outcome(SpanData span) {
        return span.getAttributes().get(AttributeKey.stringKey("oa.human-task.outcome"));
    }

    private void fails(RuntimeException failure) {
        Supplier<String> work = () -> {
            throw failure;
        };
        assertSame(failure, assertThrows(failure.getClass(), () -> telemetry.observe("decide", done -> "recorded", work)));
    }

    @Test
    void everyResultHasItsOwnFixedName() {
        assertEquals("result", telemetry.observe("decide", done -> "recorded", () -> "result"));
        for (Reason reason : Reason.values()) {
            fails(new HumanTaskException(reason, "private message"));
        }
        fails(new AuthorityLostException(AuthorityLostException.Reason.EXPIRED));
        fails(new IllegalStateException("private message"));

        List<String> outcomes = List.of("recorded", "invalid", "not_found", "denied", "conflict", "unavailable",
                "unauthorized", "error");
        assertEquals(outcomes.stream().collect(Collectors.toMap(
                outcome -> "agentic.human.actions action=decide outcome=" + outcome, outcome -> 1.0)), counted());
        assertEquals(outcomes, spans.getFinishedSpanItems().stream().map(HumanTaskTelemetryTest::outcome).toList());
        for (SpanData span : spans.getFinishedSpanItems()) {
            boolean failed = Set.of("error", "unavailable").contains(outcome(span));
            assertEquals(failed ? StatusCode.ERROR : StatusCode.UNSET, span.getStatus().getStatusCode());
        }
    }

    /** What a real decision reports: that it happened, and nothing about whom or what. */
    @Test
    void aDecisionIsCountedWithoutNamingAnyone() throws Exception {
        try (HumanTaskDatabase database = new HumanTaskDatabase()) {
            RetainedHumanTask task = new HumanTaskLifecycle(database.dataSource(), HumanTaskDatabase.Settings.of(
                    Step.approved().assignedTo(ALICE)), telemetry).open(database.waiting(BOB));
            HumanTaskService service = new HumanTaskService(database.dataSource(), new Pep(HumanTaskDatabase.shippedPolicy(),
                    new AuditTrail(database.dataSource()), Duration.ofSeconds(5), Clock.systemUTC()), telemetry,
                    Clock.systemUTC());
            Ulid decision = id();
            for (int i = 0; i < 2; i++) {
                service.decide(caller(ALICE, DECIDE), task.id(), decision, 0, HumanDecision.Outcome.APPROVE, "private");
            }
            service.get(caller(ALICE, DECIDE), task.id());
        }
        assertEquals(Map.of("agentic.human.actions action=open outcome=recorded", 1.0,
                "agentic.human.actions action=decide outcome=recorded", 1.0,
                "agentic.human.actions action=decide outcome=replayed", 1.0,
                "agentic.human.actions action=get outcome=read", 1.0), counted());
        assertEquals(4, spans.getFinishedSpanItems().size());
        for (SpanData span : spans.getFinishedSpanItems()) {
            assertEquals("oa.human-task.action", span.getName());
            assertEquals(Set.of("oa.human-task.schema", "oa.human-task.action", "oa.human-task.outcome"),
                    span.getAttributes().asMap().keySet().stream().map(AttributeKey::getKey).collect(Collectors.toSet()));
            assertEquals(List.of(), span.getEvents());
        }
    }

    /** What the platform does by itself has names of its own, so nobody takes it for the work of people. */
    @Test
    void anEscalationByThePlatformIsNotCountedAsOneByAPerson() throws Exception {
        try (HumanTaskDatabase database = new HumanTaskDatabase()) {
            Step step = Step.approved().assignedTo(ALICE).escalatingTo("carol").escalatingAfter(Duration.ofMinutes(1));
            HumanTaskLifecycle lifecycle = new HumanTaskLifecycle(database.dataSource(), HumanTaskDatabase.Settings.of(step),
                    telemetry);
            RetainedHumanTask task = lifecycle.open(database.waiting(BOB));
            database.age(task, Duration.ofMinutes(1));
            assertEquals(1, lifecycle.escalateUndecided());
            database.update("update inbox.delivery set state = 'CANCELLED' where instance_id = ?", task.instanceId().value());
            assertEquals(1, lifecycle.closeEnded());
        }
        assertEquals(Map.of("agentic.human.actions action=open outcome=recorded", 1.0,
                "agentic.human.actions action=auto_escalate outcome=recorded", 1.0,
                "agentic.human.actions action=close outcome=recorded", 1.0), counted());
    }

    @Test
    void brokenTelemetryChangesNothing() {
        SimpleMeterRegistry broken = new SimpleMeterRegistry() {
            @Override
            protected Counter newCounter(Meter.Id id) {
                throw new IllegalStateException("metrics are down");
            }
        };
        HumanTaskTelemetry uncounted = new HumanTaskTelemetry(broken, tracing);
        assertEquals("result", uncounted.observe("decide", done -> "recorded", () -> "result"));
        assertEquals(List.of("recorded"), spans.getFinishedSpanItems().stream().map(HumanTaskTelemetryTest::outcome).toList(),
                "the span ends although the counter failed");

        HumanTaskTelemetry untraced = new HumanTaskTelemetry(metrics, new io.opentelemetry.api.OpenTelemetry() {
            @Override
            public io.opentelemetry.api.trace.TracerProvider getTracerProvider() {
                return new io.opentelemetry.api.trace.TracerProvider() {
                    @Override
                    public io.opentelemetry.api.trace.Tracer get(String scope) {
                        return name -> {
                            throw new IllegalStateException("tracing is down");
                        };
                    }

                    @Override
                    public io.opentelemetry.api.trace.Tracer get(String scope, String version) {
                        return get(scope);
                    }
                };
            }

            @Override
            public io.opentelemetry.context.propagation.ContextPropagators getPropagators() {
                return io.opentelemetry.context.propagation.ContextPropagators.noop();
            }
        });
        assertEquals("result", untraced.observe("decide", done -> "recorded", () -> "result"));
        assertEquals(Map.of("agentic.human.actions action=decide outcome=recorded", 1.0), counted());
    }
}
