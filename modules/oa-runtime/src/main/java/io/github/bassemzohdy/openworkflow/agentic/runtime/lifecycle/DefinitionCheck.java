package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.runtime.StartupEvent;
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
 */
@ApplicationScoped
public class DefinitionCheck {

    /** Runs before Flow uses the definitions itself, which it does in the background in production, and before any restore. */
    void check(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent starting,
               @Any Instance<WorkflowDefinition> definitions) {
        Map<String, TreeSet<String>> unusable = new TreeMap<>();
        for (Instance.Handle<WorkflowDefinition> definition : definitions.handles()) {
            try {
                definition.get().workflow();
            } catch (RuntimeException failure) {
                // Flow has each definition twice, with its version and without.
                unusable.computeIfAbsent(reason(failure), reason -> new TreeSet<>()).add(name(definition.getBean()));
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
