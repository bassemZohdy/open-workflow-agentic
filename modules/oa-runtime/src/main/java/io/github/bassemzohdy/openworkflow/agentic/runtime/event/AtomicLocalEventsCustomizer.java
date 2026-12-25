package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.quarkiverse.flow.providers.QuarkusManagedExecutorServiceFactory;
import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.events.EventConsumer;
import io.serverlessworkflow.impl.events.EventPublisher;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.ServiceLoader;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Chooses the engine's event consumer. An explicitly configured transport is kept, as Flow would use it; only Flow's
 * otherwise implicit local broker is replaced. Listens that only the platform may answer never reach either
 * ({@link GovernedListens}).
 */
@Singleton
@Unremovable
public class AtomicLocalEventsCustomizer implements WorkflowApplicationBuilderCustomizer {
    @Inject Instance<EventConsumer<?, ?>> consumers;
    @Inject Instance<EventPublisher> publishers;
    @Inject QuarkusManagedExecutorServiceFactory executors;
    @Inject EventIngressSettings events;
    @ConfigProperty(name = "agentic.persistence.commit-timeout", defaultValue = "PT30S") Duration commitTimeout;

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        EventConsumer<?, ?> transport = consumers.isUnsatisfied()
                ? WorkflowUtils.loadFirst(EventConsumer.class).orElse(null) : consumers.get();
        if (transport == null) {
            // Use the same managed executor factory that Flow's creator installs for the application.
            var broker = new AtomicInMemoryEvents(executors);
            transport = broker;
            if (publishers.isUnsatisfied() && ServiceLoader.load(EventPublisher.class).findFirst().isEmpty()) {
                builder.withEventPublisher(broker);
            }
        }
        builder.withEventConsumer(new GovernedListens(transport, events, WaitingSteps.MOST, commitTimeout));
    }
}
