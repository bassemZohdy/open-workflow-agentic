package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.WeakHashMap;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/** What logs and traces may say about a workflow of the engine: which one it is, and never its data. */
@ApplicationScoped
@Unremovable
public class WorkflowFacts {

    /**
     * @param instance    the id that callers and operators use, or null if the registry does not know the workflow
     * @param correlation of the request that started it, or null
     * @param traceparent of its start, or null if it is not traced
     */
    record Facts(String instance, String correlation, String traceparent) {
        static final Facts UNKNOWN = new Facts(null, null, null);
    }

    private static final Logger LOG = Logger.getLogger(WorkflowFacts.class);
    private static final String STANDARD_ERRORS = "https://serverlessworkflow.io/spec/1.0.0/errors/";

    private final DataSource dataSource;
    private final Map<WorkflowContextData, Facts> known = new WeakHashMap<>();

    @Inject
    public WorkflowFacts(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** For the container's proxy. */
    protected WorkflowFacts() {
        this(null);
    }

    /** Read once for each workflow. If the database does not work, the caller has to do without. */
    public Facts of(WorkflowContextData workflow) {
        synchronized (known) {
            Facts facts = known.get(workflow);
            if (facts != null) {
                return facts;
            }
        }
        Facts facts;
        try {
            facts = read(workflow.instanceData().id());
        } catch (RuntimeException unavailable) {
            LOG.debugf(unavailable, "nothing is known about the engine instance %s", workflow.instanceData().id());
            return Facts.UNKNOWN;
        }
        synchronized (known) {
            known.put(workflow, facts);
        }
        return facts;
    }

    private Facts read(String engineInstance) {
        return Transactions.inTransaction(dataSource, connection -> {
            try (var select = connection.prepareStatement("""
                    select i.id, a.correlation_id, t.traceparent
                      from task.instance i
                      left join identity.instance_authority a on a.instance_id = i.id
                      left join task.instance_trace t on t.instance_id = i.id
                     where i.engine_instance_id = ?
                    """)) {
                select.setString(1, engineInstance);
                try (var row = select.executeQuery()) {
                    return row.next() ? new Facts(row.getString(1), row.getString(2), row.getString(3)) : Facts.UNKNOWN;
                }
            }
        });
    }

    /** The kinds of the specification. The text of an error, and a type that a definition made up, could contain data. */
    static String kind(Throwable cause) {
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            if (cause instanceof WorkflowException failure && failure.getWorkflowError() != null) {
                String type = String.valueOf(failure.getWorkflowError().type());
                return type.startsWith(STANDARD_ERRORS) ? type.substring(STANDARD_ERRORS.length()) : "other";
            }
        }
        return "other";
    }
}
