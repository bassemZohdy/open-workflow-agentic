package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.api.correlation.CorrelationIdFilter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityScope;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.api.types.DoTask;
import io.serverlessworkflow.api.types.ForTask;
import io.serverlessworkflow.api.types.ForkTask;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowException;
import io.serverlessworkflow.impl.lifecycle.TaskFailedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCancelledEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowFailedEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.Map;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

/**
 * Logs the start and the end of each workflow and its failed steps (docs/operations-observability.md). The facts are in the text
 * and also in the logging context, which becomes separate fields in the JSON format. Data of the workflow is in neither: error
 * texts can contain some, so they are logged at DEBUG only.
 */
@ApplicationScoped
@Unremovable
public class WorkflowLog implements WorkflowExecutionListener {

    static final String ENGINE_INSTANCE = "oa.engine-instance";
    static final String DEFINITION = "oa.definition";
    static final String VERSION = "oa.definition.version";
    static final String STEP = "oa.step";
    static final String OUTCOME = "oa.outcome";
    static final String ERROR = "oa.error";
    /** The name that Quarkus uses. */
    static final String TRACE = "traceId";

    private static final Logger LOG = Logger.getLogger(WorkflowLog.class);

    private final WorkflowFacts facts;

    @Inject
    public WorkflowLog(WorkflowFacts facts) {
        this.facts = facts;
    }

    /** For the container's proxy. */
    protected WorkflowLog() {
        this(null);
    }

    /** The registry knows the workflow, and the engine is about to run it. The correlation ID is that of the current request. */
    static void starting(InstanceRecord row) {
        Map<String, String> fields = new HashMap<>();
        fields.put(AuthorityScope.MDC_INSTANCE, row.id().value());
        fields.put(ENGINE_INSTANCE, row.engineInstanceId());
        fields.put(DEFINITION, row.definition().definitionId());
        fields.put(VERSION, row.definition().version());
        fields.put(OUTCOME, "starting");
        fields.put(CorrelationIdFilter.MDC_KEY, null); // The present one.
        with(fields, () -> LOG.infof("workflow %s starts: %s %s", row.id(), row.definition().definitionId(),
                row.definition().version()));
    }

    /** Gives one line of the log the workflow that it is about. The work around it does not see that. */
    public static void about(Object instance, String step, Runnable log) {
        about(AuthorityScope.MDC_INSTANCE, instance.toString(), step, log);
    }

    /** The same where only the engine's name is known. The line about the start of the workflow has both. */
    public static void aboutEngine(String engineInstance, String step, Runnable log) {
        about(ENGINE_INSTANCE, engineInstance, step, log);
    }

    private static void about(String name, String workflow, String step, Runnable log) {
        Map<String, String> fields = new HashMap<>(Map.of(name, workflow));
        if (step != null) {
            fields.put(STEP, step);
        }
        with(fields, log);
    }

    @Override
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        Map<String, String> fields = fields(event.workflowContext(), "completed", null);
        with(fields, () -> LOG.infof("workflow %s has completed", name(fields)));
    }

    @Override
    public void onWorkflowCancelled(WorkflowCancelledEvent event) {
        Map<String, String> fields = fields(event.workflowContext(), "cancelled", null);
        with(fields, () -> LOG.infof("workflow %s was cancelled", name(fields)));
    }

    @Override
    public void onWorkflowFailed(WorkflowFailedEvent event) {
        if (FlowEngineObserver.cancellationWrappedAsTimeout(event.cause())) {
            return; // The cancellation has its own event.
        }
        Map<String, String> fields = fields(event.workflowContext(), "failed", event.cause());
        with(fields, () -> {
            LOG.warnf("workflow %s has failed: %s", name(fields), describe(event.cause()));
            LOG.debugf(event.cause(), "why workflow %s has failed", name(fields));
        });
    }

    /** The workflow can handle it and go on. */
    @Override
    public void onTaskFailed(TaskFailedEvent event) {
        Object task = event.taskContext().task();
        boolean group = task instanceof DoTask || task instanceof TryTask || task instanceof ForkTask || task instanceof ForTask;
        if (group && !"timeout".equals(WorkflowFacts.kind(event.cause()))
                || FlowEngineObserver.cancellationWrappedAsTimeout(event.cause())) {
            return; // It fails because a step in it has failed.
        }
        Map<String, String> fields = fields(event.workflowContext(), "failed", event.cause());
        fields.put(STEP, event.taskContext().position().jsonPointer());
        with(fields, () -> LOG.infof("workflow %s: step %s has failed: %s", name(fields), fields.get(STEP), describe(event.cause())));
    }

    private Map<String, String> fields(WorkflowContextData workflow, String outcome, Throwable cause) {
        Map<String, String> fields = new HashMap<>();
        var document = workflow.definition().workflow().getDocument();
        fields.put(ENGINE_INSTANCE, workflow.instanceData().id());
        fields.put(DEFINITION, document.getNamespace() + "/" + document.getName());
        fields.put(VERSION, document.getVersion());
        fields.put(OUTCOME, outcome);
        if (cause != null) {
            fields.put(ERROR, WorkflowFacts.kind(cause));
        }
        WorkflowFacts.Facts known = facts.of(workflow);
        fields.put(AuthorityScope.MDC_INSTANCE, known.instance());
        fields.put(CorrelationIdFilter.MDC_KEY, known.correlation());
        if (known.traceparent() != null) {
            fields.put(TRACE, known.traceparent().split("-")[1]);
        }
        return fields;
    }

    /** A workflow that the registry does not know, for example a sub-workflow, has only the engine's name. */
    private static String name(Map<String, String> fields) {
        String instance = fields.get(AuthorityScope.MDC_INSTANCE);
        return instance != null ? instance : "(engine instance " + fields.get(ENGINE_INSTANCE) + ")";
    }

    /** The kind of the error and the class of its cause. */
    private static String describe(Throwable cause) {
        Throwable root = cause;
        int status = 0;
        for (int depth = 0; root != null && depth < 8; depth++, root = root.getCause()) {
            if (status == 0 && root instanceof WorkflowException failure && failure.getWorkflowError() != null) {
                status = failure.getWorkflowError().status();
            }
            if (root.getCause() == null) {
                break;
            }
        }
        return WorkflowFacts.kind(cause) + (status > 0 ? ", status " + status : "")
                + (root == null ? "" : " (" + root.getClass().getName() + ")");
    }

    /** Leaves the logging context of the thread as it was. */
    private static void with(Map<String, String> fields, Runnable log) {
        Map<String, Object> before = new HashMap<>();
        fields.keySet().forEach(key -> before.put(key, MDC.get(key)));
        OwnContext.call(() -> {
            Map<String, Object> outside = new HashMap<>();
            fields.forEach((key, value) -> {
                outside.put(key, MDC.get(key));
                put(key, value == null ? before.get(key) : value); // A field that is not known stays as it is.
            });
            try {
                log.run();
            } finally {
                outside.forEach(WorkflowLog::put);
            }
            return null;
        });
    }

    private static void put(String key, Object value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
