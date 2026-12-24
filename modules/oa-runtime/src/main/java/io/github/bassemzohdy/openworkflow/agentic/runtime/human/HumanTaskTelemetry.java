package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The metric and the span of human task work, schema v1. Both carry only fixed action and outcome names: no person, task,
 * tenant or text. A telemetry failure never changes the work or its result.
 */
@ApplicationScoped
public class HumanTaskTelemetry {

    static final String METRIC = "agentic.human.actions";
    static final String SPAN = "oa.human-task.action";

    private final MeterRegistry metrics;
    private final Tracer tracer;

    @Inject
    public HumanTaskTelemetry(MeterRegistry metrics, OpenTelemetry telemetry) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tracer = telemetry.getTracer("io.github.bassemzohdy.openworkflow.human-tasks", "1.0");
    }

    /** Runs the work once. {@code outcome} names a normal result; a refusal is named by its reason. */
    <T> T observe(String action, Function<T, String> outcome, Supplier<T> work) {
        Span span = started();
        String ended = "error";
        try {
            T result = work.get();
            ended = outcome.apply(result);
            return result;
        } catch (HumanTaskException refused) {
            ended = refused.reason().name().toLowerCase(Locale.ROOT);
            throw refused;
        } catch (AuthorityLostException lost) {
            ended = "unauthorized";
            throw lost;
        } finally {
            end(span, action, ended);
        }
    }

    private Span started() {
        try {
            return tracer.spanBuilder(SPAN).startSpan();
        } catch (RuntimeException unavailable) {
            return Span.getInvalid();
        }
    }

    private void end(Span span, String action, String outcome) {
        quietly(() -> metrics.counter(METRIC, "action", action, "outcome", outcome).increment());
        quietly(() -> {
            span.setAttribute("oa.human-task.schema", "1");
            span.setAttribute("oa.human-task.action", action);
            span.setAttribute("oa.human-task.outcome", outcome);
            if ("error".equals(outcome) || "unavailable".equals(outcome)) {
                span.setStatus(StatusCode.ERROR, "human task work did not complete");
            }
            span.end();
        });
    }

    /** Telemetry is optional; the history row and the audit event are not. */
    private static void quietly(Runnable report) {
        try {
            report.run();
        } catch (RuntimeException unavailable) {
            // The work and its result stand.
        }
    }
}
