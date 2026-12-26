package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.serverlessworkflow.impl.*;
import io.serverlessworkflow.impl.WorkflowError;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import jakarta.transaction.*;
import java.sql.SQLException;
import java.util.UUID;
import java.time.Instant;
import javax.sql.DataSource;

/** Serializes actual SDK mutations with cancellation cleanup in the SAME JPA writer transaction. */
@ApplicationScoped @Alternative @Priority(1)
public class CancellationAwareJpaOperations extends StepRecordingOperations {
    @Inject DataSource checkpointDataSource;
    @Inject TransactionManager checkpointTransactions;

    private void lock(WorkflowContextData workflow, boolean cleanup) {
        try {
            if (checkpointTransactions.getStatus() != Status.STATUS_ACTIVE)
                throw new IllegalStateException("actual SDK writer transaction required");
            String id = workflow.instanceData().id();
            // No retained connection/lock after JTA completion.
            try (var c = checkpointDataSource.getConnection()) {
                CheckpointLock.take(c, workflow.definition().application().id(), id);
            }
            // Check after acquiring the lock. If cancellation races a write already inside, its cleanup waits
            // for that transaction and removes its rows; a write arriving after cleanup cannot resurrect them.
            if (!cleanup && workflow.instanceData().status() == WorkflowStatus.CANCELLED)
                throw new CancelledCheckpointException();
            requireHeldHere(id);
        } catch (SQLException | SystemException unavailable) {
            throw new StoreUnavailableException("SDK checkpoint serialization unavailable",unavailable);
        }
    }

    /**
     * Refuses the records of a process that has lost the workflow to another one (WP-109). Nobody takes the workflow before the
     * end of this transaction, because that needs the same lock. Nobody holds a workflow before it begins, and the registry
     * does not know one that runs as a step of another.
     */
    private void requireHeldHere(String engineId) throws SQLException {
        try (var c = checkpointDataSource.getConnection();
             var s = c.prepareStatement("select holder from task.instance where engine_instance_id = ?")) {
            s.setString(1, engineId);
            try (var row = s.executeQuery()) {
                if (row.next()) {
                    UUID holder = row.getObject(1, UUID.class);
                    if (holder != null && !holder.equals(holders.id())) throw new HeldElsewhereException();
                }
            }
        }
    }

    /**
     * Locks the workflow for the record of a step. The engine reports the end of a workflow before it removes the records
     * under the same lock, so a step that it had given up cannot bring back a part of them.
     */
    private void lockForStep(WorkflowContextData workflow, TaskContextData step) {
        lock(workflow, false);
        WorkflowStatus status = workflow.instanceData().status();
        if (status == WorkflowStatus.COMPLETED || status == WorkflowStatus.FAULTED) throw new LateStepException();
        // The time limit of an attempt can pass while one of its steps is recorded. What is recorded first decides.
        if (isInFailedAttempt(workflow, step)) throw new LateStepException();
    }

    /** Takes the SDK checkpoint advisory lock before registry/owner locks in the caller's active JTA transaction. */
    public void lockForOwnerFence(WorkflowContextData workflow) { lock(workflow, true); }

    @Override public void writeInstanceData(WorkflowContextData w) { lock(w,false); super.writeInstanceData(w); }
    @Override public void writeCompletedTask(WorkflowContextData w, TaskContextData t) { lockForStep(w,t); super.writeCompletedTask(w,t); }
    @Override public void writeRetryTask(WorkflowContextData w, TaskContextData t) { lockForStep(w,t); super.writeRetryTask(w,t); }
    @Override public void writeHandledFailure(WorkflowContextData w, TaskContextData t, int attempt, WorkflowError error, Instant next) {
        lockForStep(w,t); super.writeHandledFailure(w,t,attempt,error,next);
    }
    @Override public void writeStatus(WorkflowContextData w, WorkflowStatus s) { lock(w,false); super.writeStatus(w,s); }
    @Override public void clearStatus(WorkflowContextData w) { lock(w,false); super.clearStatus(w); }
    @Override public void removeProcessInstance(WorkflowContextData w) { lock(w,true); super.removeProcessInstance(w); }

    /**
     * Opt-in pending-cancellation writer hook. The receipt and SDK deletion join the SAME active JPA transaction;
     * the proposed schema's deferred constraint refuses a commit unless the exact checkpoint was removed.
     */
    public void removePendingWithReceipt(WorkflowContextData workflow) {
        if (!(workflow.instanceData() instanceof CancellableRestoredWorkflowInstance guarded)
                || !guarded.pendingCancellationRequested())
            throw new IllegalStateException("pending cancellation evidence requires a guarded restored instance");
        lock(workflow, true);
        var definition = workflow.definition().id();
        String definitionId = definition.namespace() + "/" + definition.name();
        // A previous attempt may have committed even if its caller observed an I/O failure. Only accept the
        // exact durable fact, still bound to this cancellation request, with the SDK checkpoint absent.
        try (var c = checkpointDataSource.getConnection();
             var q = c.prepareStatement("""
                     select 1 from task.pending_cancellation_receipt r
                     join task.instance i on i.id = r.instance_id
                     where r.application_id = ? and r.engine_instance_id = ?
                       and r.definition_id = ? and r.definition_version = ?
                       and i.status = 'CANCEL_REQUESTED' and i.engine_instance_id = r.engine_instance_id
                       and i.definition_id = r.definition_id and i.definition_version = r.definition_version
                       and not exists (select 1 from public.workflowinstanceentity w
                                       where w.applicationid = r.application_id and w.instanceid = r.engine_instance_id)
                     for update of i
                     """)) {
            q.setQueryTimeout(5);
            q.setString(1, workflow.definition().application().id());
            q.setString(2, workflow.instanceData().id());
            q.setString(3, definitionId);
            q.setString(4, definition.version());
            try (var result = q.executeQuery()) { if (result.next()) return; }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("pending cancellation receipt unavailable", unavailable);
        }
        try (var c = checkpointDataSource.getConnection();
             var q = c.prepareStatement("""
                     insert into task.pending_cancellation_receipt
                         (instance_id, application_id, engine_instance_id, definition_id, definition_version)
                     select i.id, ?, i.engine_instance_id, i.definition_id, i.definition_version
                       from task.instance i where i.engine_instance_id = ? and i.status = 'CANCEL_REQUESTED'
                         and i.definition_id = ? and i.definition_version = ?
                     """)) {
            q.setQueryTimeout(5);
            q.setString(1, workflow.definition().application().id());
            q.setString(2, workflow.instanceData().id());
            q.setString(3, definitionId);
            q.setString(4, definition.version());
            if (q.executeUpdate() != 1) throw new IllegalStateException("pending cancellation registry binding unavailable");
            super.removeProcessInstance(workflow);
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("pending cancellation receipt unavailable", unavailable);
        }
    }
}
