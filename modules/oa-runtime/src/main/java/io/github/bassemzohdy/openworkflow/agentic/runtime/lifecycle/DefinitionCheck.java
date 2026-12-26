package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.api.types.Workflow;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.smallrye.common.annotation.Identifier;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.CreationException;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.interceptor.Interceptor;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Keeps the application from starting without one of its workflow definitions. Flow only logs that a definition cannot be
 * used, and serves the others. Then nobody could start such a workflow, and the ones that were running before a restart would
 * be missing in the engine.
 *
 * <p>A definition with a {@code schedule} cannot be used either. The engine would start it when an event comes, without an
 * owner and past the registry, and never at the times that it names. Only the deployment says what starts a workflow.
 */
@ApplicationScoped
public class DefinitionCheck {

    private static final String OWN_SCHEDULE = "remove its \"schedule\", and approve the times with agentic.schedule.starts or the "
            + "events with agentic.events.starts";

    /** Runs before Flow uses the definitions itself, which it does in the background in production, and before any restore. */
    void check(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent starting,
               @Any Instance<WorkflowDefinition> definitions) {
        Map<String, TreeSet<String>> unusable = new TreeMap<>();
        for (Instance.Handle<WorkflowDefinition> definition : definitions.handles()) {
            String reason = null;
            try {
                Workflow workflow = definition.get().workflow();
                WorkflowTimeLimit.of(workflow);
                if (workflow.getSchedule() != null) {
                    reason = OWN_SCHEDULE;
                }
            } catch (RuntimeException failure) {
                reason = reason(failure);
            }
            if (reason != null) {
                // Flow has each definition twice, with its version and without.
                unusable.computeIfAbsent(reason, same -> new TreeSet<>()).add(name(definition.getBean()));
            }
        }
        if (!unusable.isEmpty()) {
            throw new IllegalStateException("workflow definitions that cannot be used, by reason: " + unusable);
        }
    }

    private static String reason(Throwable failure) {
        Throwable reason = failure;
        while (reason instanceof CreationException && reason.getCause() != null) {
            reason = reason.getCause();
        }
        return reason.toString();
    }

    private static String name(Bean<?> definition) {
        return definition.getQualifiers().stream().filter(Identifier.class::isInstance)
                .map(identifier -> ((Identifier) identifier).value()).findFirst().orElseGet(definition::toString);
    }
}
