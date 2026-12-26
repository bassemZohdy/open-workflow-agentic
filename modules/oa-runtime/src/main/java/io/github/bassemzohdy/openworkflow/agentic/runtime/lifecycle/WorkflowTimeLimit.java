package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.serverlessworkflow.api.types.DoTimeout;
import io.serverlessworkflow.api.types.Timeout;
import io.serverlessworkflow.api.types.Workflow;
import io.serverlessworkflow.impl.WorkflowUtils;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * The time that a definition gives a whole workflow: the {@code timeout} at its top. The engine ignores it. So the registry
 * keeps the deadline of each instance, and the reconciler ends the workflow after it (docs/lifecycle.md, section 9.17).
 */
final class WorkflowTimeLimit {

    /** A longer one is a mistake, and the database might not know the date. */
    private static final Duration LONGEST = Duration.ofDays(36_500);

    private WorkflowTimeLimit() {
    }

    /** @throws IllegalArgumentException the limit cannot be used, so the application does not start ({@link DefinitionCheck}) */
    static Optional<Duration> of(Workflow definition) {
        if (definition.getTimeout() == null) {
            return Optional.empty();
        }
        Timeout timeout = timeout(definition, definition.getTimeout());
        if (timeout == null || timeout.getAfter() == null) {
            throw new IllegalArgumentException("the time limit of the whole workflow is not defined");
        }
        if (timeout.getAfter().getDurationExpression() != null) {
            throw new IllegalArgumentException("the time limit of the whole workflow has to be a fixed time");
        }
        Duration limit;
        try { // Without an expression, nothing about a running workflow is needed.
            limit = WorkflowUtils.fromTimeoutAfter(null, timeout.getAfter()).apply(null, null, null);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("the time limit of the whole workflow is not a duration", invalid);
        }
        if (limit.compareTo(Duration.ofMillis(1)) < 0 || limit.compareTo(LONGEST) > 0) {
            throw new IllegalArgumentException("the time limit of the whole workflow has to be between a millisecond and 100 years");
        }
        return Optional.of(limit);
    }

    private static Timeout timeout(Workflow definition, DoTimeout timeout) {
        if (timeout.getTimeoutReference() == null) {
            return timeout.getTimeoutDefinition();
        }
        return definition.getUse() == null || definition.getUse().getTimeouts() == null ? null
                : definition.getUse().getTimeouts().getAdditionalProperties().get(timeout.getTimeoutReference());
    }
}
