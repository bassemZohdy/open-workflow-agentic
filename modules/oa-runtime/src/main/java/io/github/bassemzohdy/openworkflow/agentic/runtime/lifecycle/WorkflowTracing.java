package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowException;
import io.serverlessworkflow.impl.executors.CallableTask;
import io.serverlessworkflow.impl.executors.CallableTaskProxyBuilder;
import io.serverlessworkflow.impl.lifecycle.TaskCancelledEvent;
import io.serverlessworkflow.impl.lifecycle.TaskCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskFailedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCancelledEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowFailedEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The trace of a workflow: its start, its steps, what they do, and its end, also if a later process goes on with it
 * (docs/operations-observability.md).
 *
 * <p>The start is stored with the instance if it is recorded. Whatever happens to the workflow later becomes a part of the same
 * trace. A process that stops loses the spans of the steps that run at that moment, and nothing else.
 *
 * <p>Nothing here may disturb a workflow. If tracing fails, the workflow goes on without it.
 */
@ApplicationScoped
@Unremovable
public class WorkflowTracing implements WorkflowExecutionListener, WorkflowApplicationBuilderCustomizer {

    private static final Logger LOG = Logger.getLogger(WorkflowTracing.class);
    private static final String STANDARD_ERRORS = "https://serverlessworkflow.io/spec/1.0.0/errors/";

    /** What this process knows of the trace of a workflow. */
    private static final class Trace {
        /** Null if the workflow is not traced. */
        private Context start;
        private String instance;
        private String correlation;
        private final Map<TaskContextData, Span> steps = new WeakHashMap<>();
        private boolean ended;
    }

    private final boolean enabled;
    private final Tracer tracer;
    private final DataSource dataSource;
    private final Map<WorkflowContextData, Trace> traces = new WeakHashMap<>();

    @Inject
    public WorkflowTracing(OpenTelemetry telemetry, DataSource dataSource,
                           @ConfigProperty(name = "quarkus.otel.sdk.disabled", defaultValue = "false") boolean disabled) {
        this(disabled ? null : telemetry.getTracer("io.github.bassemzohdy.openworkflow.workflow", "1.0"), dataSource);
    }

    private WorkflowTracing(Tracer tracer, DataSource dataSource) {
        this.enabled = tracer != null;
        this.tracer = tracer;
        this.dataSource = dataSource;
    }

    /** For the container's proxy. */
    protected WorkflowTracing() {
        this(null, null);
    }

    /** For callers without a container. */
    static WorkflowTracing off() {
        return new WorkflowTracing(null, null);
    }

    /** Traces the start of a workflow. */
    public <T> T start(Supplier<T> start) {
        if (!enabled) {
            return start.get();
        }
        Span span = tracer.spanBuilder("oa.workflow.start").startSpan();
        try (Scope current = Context.current().with(span).makeCurrent()) {
            T result = start.get();
            span.setAttribute("oa.workflow.outcome", "completed");
            return result;
        } catch (RuntimeException | Error failure) {
            span.setAttribute("oa.workflow.outcome", "failed");
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            span.end();
        }
    }

    /** Stores the present trace with the instance, in the transaction that creates it. */
    public InstanceStore.InsertHook store(InstanceStore.InsertHook others) {
        SpanContext span = enabled ? Span.current().getSpanContext() : SpanContext.getInvalid();
        if (!span.isValid() || !span.isSampled()) {
            return others;
        }
        return (connection, instance) -> {
            insert(connection, instance, span);
            if (others != null) {
                others.afterInsert(connection, instance);
            }
        };
    }

    private static void insert(Connection connection, Ulid instance, SpanContext span) throws SQLException {
        try (var insert = connection.prepareStatement("insert into task.instance_trace (instance_id, traceparent) values (?, ?)")) {
            insert.setString(1, instance.value());
            insert.setString(2, "00-" + span.getTraceId() + "-" + span.getSpanId() + "-01");
            insert.executeUpdate();
        }
    }

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        if (enabled) {
            builder.withCallableProxy(new CallableTaskProxyBuilder() {
                /** Around all others, so that what they do belongs to the step. */
                @Override
                public int priority() {
                    return 1_000_000;
                }

                @Override
                public CallableTask build(CallableTask call) {
                    return (workflow, step, input) -> {
                        try (Scope current = contextOf(workflow, step).makeCurrent()) {
                            return call.apply(workflow, step, input);
                        }
                    };
                }
            });
        }
    }

    private Context contextOf(WorkflowContextData workflow, TaskContextData step) {
        synchronized (traces) {
            Trace trace = traces.get(workflow);
            Span span = trace == null ? null : trace.steps.get(step);
            return span == null ? Context.current() : Context.root().with(span);
        }
    }

    @Override
    public void onTaskStarted(TaskStartedEvent event) {
        begin(event.workflowContext(), event.taskContext());
    }

    @Override
    public void onTaskRetried(TaskRetriedEvent event) {
        begin(event.workflowContext(), event.taskContext());
    }

    @Override
    public void onTaskCompleted(TaskCompletedEvent event) {
        end(event.workflowContext(), event.taskContext(), "completed", null);
    }

    @Override
    public void onTaskFailed(TaskFailedEvent event) {
        end(event.workflowContext(), event.taskContext(), "failed", event.cause());
    }

    @Override
    public void onTaskCancelled(TaskCancelledEvent event) {
        end(event.workflowContext(), event.taskContext(), "cancelled", null);
    }

    @Override
    public void onWorkflowCompleted(WorkflowCompletedEvent event) {
        end(event.workflowContext(), "completed", null);
    }

    @Override
    public void onWorkflowFailed(WorkflowFailedEvent event) {
        boolean cancelled = FlowEngineObserver.cancellationWrappedAsTimeout(event.cause());
        end(event.workflowContext(), cancelled ? "cancelled" : "failed", cancelled ? null : event.cause());
    }

    @Override
    public void onWorkflowCancelled(WorkflowCancelledEvent event) {
        end(event.workflowContext(), "cancelled", null);
    }

    private void begin(WorkflowContextData workflow, TaskContextData step) {
        Trace trace = traceOf(workflow);
        if (trace == null) {
            return;
        }
        synchronized (traces) {
            if (trace.ended || trace.steps.containsKey(step)) {
                return;
            }
            Span group = step instanceof TaskContext context
                    ? context.parent().map(trace.steps::get).orElse(null) : null;
            Span span = describe(tracer.spanBuilder("oa.workflow.step")
                    .setParent(group == null ? trace.start : Context.root().with(group)).startSpan(), workflow, trace);
            span.setAttribute("oa.workflow.step", step.position().jsonPointer());
            if (step.iteration() > 1) {
                span.setAttribute("oa.workflow.step.iteration", step.iteration());
            }
            if (step.retryAttempt() > 0) {
                span.setAttribute("oa.workflow.step.retry", step.retryAttempt());
            }
            trace.steps.put(step, span);
        }
    }

    private void end(WorkflowContextData workflow, TaskContextData step, String outcome, Throwable cause) {
        Span span;
        synchronized (traces) {
            Trace trace = traces.get(workflow);
            span = trace == null ? null : trace.steps.remove(step);
        }
        if (span != null) {
            end(span, outcome, cause);
        }
    }

    /** One span over the whole time. It cannot be open all the time, because the process may end earlier than the workflow. */
    private void end(WorkflowContextData workflow, String outcome, Throwable cause) {
        Trace trace = traceOf(workflow);
        if (trace == null) {
            return;
        }
        Map<TaskContextData, Span> open;
        synchronized (traces) {
            if (trace.ended) {
                return;
            }
            trace.ended = true;
            open = new HashMap<>(trace.steps);
            trace.steps.clear();
        }
        open.values().forEach(step -> end(step, "abandoned", null)); // For example a wait whose time was over.
        var run = tracer.spanBuilder("oa.workflow.run").setParent(trace.start);
        if (workflow.instanceData().startedAt() != null) {
            run.setStartTimestamp(workflow.instanceData().startedAt());
        }
        end(describe(run.startSpan(), workflow, trace), outcome, cause);
    }

    private static Span describe(Span span, WorkflowContextData workflow, Trace trace) {
        var definition = workflow.definition().workflow().getDocument();
        span.setAttribute("oa.workflow.schema", "1");
        span.setAttribute("oa.workflow.instance", trace.instance);
        span.setAttribute("oa.workflow.definition", definition.getNamespace() + "/" + definition.getName());
        span.setAttribute("oa.workflow.definition.version", definition.getVersion());
        if (trace.correlation != null) {
            span.setAttribute("oa.correlation.id", trace.correlation);
        }
        return span;
    }

    private static void end(Span span, String outcome, Throwable cause) {
        span.setAttribute("oa.workflow.outcome", outcome);
        if (cause != null) {
            span.setAttribute("oa.workflow.error", kind(cause));
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
    }

    /** The kinds of the specification. The text of an error, and a type that a definition made up, could contain data. */
    private static String kind(Throwable cause) {
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof WorkflowException failure && failure.getWorkflowError() != null) {
                String type = String.valueOf(failure.getWorkflowError().type());
                return type.startsWith(STANDARD_ERRORS) ? type.substring(STANDARD_ERRORS.length()) : "other";
            }
        }
        return "other";
    }

    /** Null if the workflow is not traced. */
    private Trace traceOf(WorkflowContextData workflow) {
        if (!enabled) {
            return null;
        }
        Trace trace;
        synchronized (traces) {
            trace = traces.get(workflow);
        }
        if (trace == null) {
            Trace read = read(workflow.instanceData().id());
            synchronized (traces) {
                trace = traces.computeIfAbsent(workflow, unknown -> read);
            }
        }
        return trace.start == null ? null : trace;
    }

    private Trace read(String engineInstance) {
        Trace trace = new Trace();
        try {
            Transactions.inTransaction(dataSource, connection -> {
                try (var select = connection.prepareStatement("""
                        select i.id, t.traceparent, a.correlation_id
                          from task.instance i
                          join task.instance_trace t on t.instance_id = i.id
                          left join identity.instance_authority a on a.instance_id = i.id
                         where i.engine_instance_id = ?
                        """)) {
                    select.setString(1, engineInstance);
                    try (var row = select.executeQuery()) {
                        if (row.next()) {
                            String[] parts = row.getString(2).split("-");
                            trace.instance = row.getString(1);
                            trace.correlation = row.getString(3);
                            trace.start = Context.root().with(Span.wrap(SpanContext.createFromRemoteParent(parts[1], parts[2],
                                    TraceFlags.getSampled(), TraceState.getDefault())));
                        }
                    }
                }
                return null;
            });
        } catch (RuntimeException unavailable) {
            LOG.debugf(unavailable, "workflow %s goes on without a trace", engineInstance);
        }
        return trace;
    }
}
