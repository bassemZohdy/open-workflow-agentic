package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The metric and the span of event deliveries, schema v1. Both carry only fixed names: no event, producer, tenant or workflow.
 * A telemetry failure never changes a delivery.
 */
@ApplicationScoped
public class EventDeliveryTelemetry {

    static final String METRIC = "agentic.events.deliveries";
    static final String SPAN = "oa.event.delivery";

    private static final List<String> OUTCOMES = List.of("delivered", "held", "unusable", "error");
    private final MeterRegistry metrics;
    private final Tracer tracer;

    @Inject
    public EventDeliveryTelemetry(MeterRegistry metrics, OpenTelemetry telemetry) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tracer = telemetry.getTracer("io.github.bassemzohdy.openworkflow.events", "1.0");
    }

    EventDelivery.Progress observe(Supplier<EventDelivery.Progress> delivery) {
        Span span = started();
        String outcome = "error";
        try {
            EventDelivery.Progress progress = delivery.get();
            outcome = progress == EventDelivery.Progress.DONE ? "delivered" : "held";
            return progress;
        } finally {
            end(span, outcome);
        }
    }

    /** A step cannot read an event that was meant for it, and leaves it in the inbox. */
    void unusable() {
        count("unusable");
    }

    private Span started() {
        try {
            return tracer.spanBuilder(SPAN).startSpan();
        } catch (RuntimeException unavailable) {
            return Span.getInvalid();
        }
    }

    private void end(Span span, String outcome) {
        count(outcome);
        quietly(() -> {
            span.setAttribute("oa.event.schema", "1");
            span.setAttribute("oa.event.outcome", outcome);
            if ("error".equals(outcome)) {
                span.setStatus(StatusCode.ERROR, "the event was not delivered");
            }
            span.end();
        });
    }

    private void count(String outcome) {
        quietly(() -> metrics.counter(METRIC, "outcome", outcome).increment());
    }

    /** Telemetry is optional; the audit events of the inbox are not. */
    private static void quietly(Runnable report) {
        try {
            report.run();
        } catch (RuntimeException unavailable) {
            // The delivery and its result stand.
        }
    }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        OUTCOMES.forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }
}
