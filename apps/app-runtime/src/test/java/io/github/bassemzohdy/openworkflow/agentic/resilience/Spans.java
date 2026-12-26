package io.github.bassemzohdy.openworkflow.agentic.resilience;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Singleton;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps what the application would send to a collector. */
@Alternative
@Singleton
public class Spans implements SpanExporter {

    private static final List<SpanData> ENDED = new CopyOnWriteArrayList<>();

    /** With the real SDK and every trace recorded. */
    static final Map<String, String> SETTINGS = Map.of("quarkus.otel.sdk.disabled", "false",
            "quarkus.otel.traces.sampler", "always_on", "quarkus.otel.bsp.schedule.delay", "10ms");

    static List<SpanData> of(String trace) {
        return ENDED.stream().filter(span -> span.getTraceId().equals(trace)).toList();
    }

    static List<SpanData> all() {
        return List.copyOf(ENDED);
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        ENDED.addAll(spans);
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }
}
