package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkiverse.flow.persistence.common.FlowPersistenceConfig;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceHandlers;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.List;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * Reads the workflows that an earlier process left and holds them back, without a start. The reconciler starts each one
 * after its own checks (ADR 0019). Flow's restore does this no more: since 1.4.0 it starts everything that it finds, also
 * workflows that are cancelled, that another replica runs or that lost their authority. So it has to be off.
 */
@ApplicationScoped
public class WorkflowRestore {

    private static final Logger LOG = Logger.getLogger(WorkflowRestore.class);

    @Inject PersistenceInstanceHandlers handlers;
    @Inject WorkflowApplication application;
    @Inject FlowPersistenceConfig config;

    /** Before the definitions are warmed up, which is when Flow would start the workflows. */
    void refuseTheRestoreOfFlow(@Observes @Priority(jakarta.interceptor.Interceptor.Priority.PLATFORM_BEFORE) StartupEvent event) {
        if (config.autoRestore()) {
            throw new IllegalStateException("quarkus.flow.persistence.auto-restore has to be false: Flow would start restored "
                    + "workflows before the reconciler has checked them");
        }
    }

    /** At the default priority, so before the reconciler. */
    void restore(@Observes WorkflowApplicationReadyEvent event) {
        List<String> excluded = config.excludeWorkflows().orElse(List.of());
        for (WorkflowDefinition definition : application.workflowDefinitions().values()) {
            var id = definition.id();
            if (excluded.contains(String.join(":", id.namespace(), id.name(), id.version()))) {
                continue;
            }
            try (Stream<WorkflowInstance> workflows = handlers.reader().scanAll(definition)) {
                // Reading a workflow holds it. Not count(), which may leave the workflows unread.
                int held = workflows.mapToInt(workflow -> 1).sum();
                if (held > 0) {
                    LOG.infof("%d workflows of %s are restored and held back", held, id);
                }
            }
        }
    }
}
