package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/** Tells how many workflows should run and do not, so that somebody is told (docs/operations-observability.md). */
@ApplicationScoped
public class ReconcilerMetrics {

    static final String ABSENT = "agentic.workflows.absent";

    private final Reconciler reconciler;
    private final MeterRegistry metrics;

    @Inject
    public ReconcilerMetrics(Reconciler reconciler, MeterRegistry metrics) {
        this.reconciler = reconciler;
        this.metrics = metrics;
    }

    void register(@Observes StartupEvent starting) {
        metrics.find(ABSENT).meters().forEach(metrics::remove); // Of an earlier application in this process.
        Gauge.builder(ABSENT, reconciler, one -> one.absent().isPresent() ? one.absent().getAsInt() : Double.NaN)
                .description("Workflows that should run although the engine does not have them; NaN if this is not known")
                .register(metrics);
    }
}
