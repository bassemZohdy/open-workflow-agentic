package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineEnd;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.FlowEngineObserver;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleFaults;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.PatientDataSource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceWriter;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinitionData;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceOperations;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Records in the registry that the engine has begun a workflow and how it ended (WP-109), each in the transaction that
 * stores the engine's first record of it or deletes its records.
 *
 * <p>While the engine has records, they show that the workflow goes on. Before and after that nothing else would show what
 * happened, because the registry is told in a transaction of its own, before or after this one, and a crash can come in
 * between. The end is not recorded if the registry was told first.
 */
@ApplicationScoped
@Typed(EngineStateWriter.class)
public class EngineStateWriter extends JpaInstanceWriter implements EngineRecords {

    private static final Logger LOG = Logger.getLogger(EngineStateWriter.class);

    @Inject DataSource registry;
    @Inject PatientDataSource patient;
    @Inject LifecycleFaults faults;
    @Inject CancellationAwareJpaOperations records;
    @Inject WorkflowHolders holders;

    /** The engine runs no step before this transaction is committed. */
    @Override
    protected CompletableFuture<Void> doStartInstance(Consumer<PersistenceInstanceOperations> firstRecord,
                                                      WorkflowContextData workflow) {
        faults.hit(LifecycleFaults.BEFORE_FIRST_RECORD);
        return super.doStartInstance(firstRecord.andThen(__ -> begin(workflow.instanceData().id())), workflow);
    }

    /**
     * No workflow begins twice, or after its end. If this process was paused before the first record, another one can have
     * started the workflow again or ended it, and the engine's own records need not show it any more.
     */
    private void begin(String engineId) {
        try (var connection = registry.getConnection(); var update = connection.prepareStatement("""
                update task.instance set engine_start = 'STARTED', holder = ?
                  from (select id, engine_start, engine_end, status, holder from task.instance
                         where engine_instance_id = ? for update) before
                 where instance.id = before.id
                returning before.engine_start = 'STARTED' or before.engine_end is not null
                       or before.status in ('COMPLETED', 'FAILED', 'CANCELLED')
                       or (before.holder <> instance.holder) is true
                """)) {
            update.setObject(1, holders.id());
            update.setString(2, engineId);
            // The registry does not hold a workflow that another one runs as a step.
            try (var late = update.executeQuery()) {
                if (late.next() && late.getBoolean(1)) {
                    WorkflowLog.aboutEngine(engineId, null,
                            () -> LOG.warnf("the workflow with the engine id %s has begun or ended elsewhere; it does not run here", engineId));
                    throw new LateBeginningException();
                }
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the registry could not record the beginning of a workflow", unavailable);
        }
    }

    @Override
    public CompletableFuture<Void> completed(WorkflowContextData workflow) {
        return remove(workflow, EngineEnd.COMPLETED, false);
    }

    @Override
    public CompletableFuture<Void> aborted(WorkflowContextData workflow) {
        return remove(workflow, EngineEnd.CANCELLED, false);
    }

    @Override
    public CompletableFuture<Void> failed(WorkflowContextData workflow, Throwable cause) {
        return remove(workflow, EngineEnd.FAULTED, FlowEngineObserver.cancellationWrappedAsTimeout(cause));
    }

    private CompletableFuture<Void> remove(WorkflowContextData workflow, EngineEnd end, boolean cancelledIfRequested) {
        return doCompleteInstance(operations -> {
            // This takes the checkpoint lock, which comes before the registry row in the order of all locks.
            operations.removeProcessInstance(workflow);
            record(workflow.instanceData().id(), end, cancelledIfRequested);
        }, workflow);
    }

    @Override
    public CompletableFuture<Void> failureHandled(WorkflowContextData workflow, TaskContextData attempted, int attempt,
                                                  WorkflowError error, Instant nextAttempt) {
        return doTransaction(__ -> records.writeHandledFailure(workflow, attempted, attempt, error, nextAttempt), workflow);
    }

    @Override
    public CompletableFuture<Void> timeLimitBegins(WorkflowContextData workflow, TaskContextData step, TimeLimits.Kind kind,
            Instant end) {
        return doTransaction(__ -> records.writeTimeLimit(workflow, step, kind, end), workflow);
    }

    @Override
    public CompletableFuture<Instant> pauseBegins(WorkflowContextData workflow, TaskContextData pause, Instant end) {
        var recorded = new AtomicReference<Instant>();
        return doTransaction(__ -> recorded.set(records.writePause(workflow, pause, end)), workflow)
                .thenApply(__ -> recorded.get());
    }

    /** The data source hands out the connection of the transaction in progress. */
    private void record(String engineId, EngineEnd end, boolean cancelledIfRequested) {
        try (var connection = registry.getConnection(); var update = connection.prepareStatement("""
                update task.instance
                   set engine_end = case when ? and status = 'CANCEL_REQUESTED' then 'CANCELLED' else ? end
                 where engine_instance_id = ? and status not in ('COMPLETED', 'FAILED', 'CANCELLED')
                """)) {
            update.setBoolean(1, cancelledIfRequested);
            update.setString(2, end.name());
            update.setString(3, engineId);
            update.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the registry could not record the end of a workflow", unavailable);
        }
    }

    @Override
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    protected void doTransaction(Consumer<PersistenceInstanceOperations> operation, WorkflowDefinitionData definition) {
        // The transaction keeps this connection. Until there is one, nothing has been written, so a full pool is no failure.
        try (var ignored = patient.getConnection()) {
            LOG.trace("the checkpoint has a connection");
        } catch (SQLException none) {
            throw new StoreUnavailableException("no database connection for a checkpoint", none);
        }
        super.doTransaction(operation, definition);
    }
}
