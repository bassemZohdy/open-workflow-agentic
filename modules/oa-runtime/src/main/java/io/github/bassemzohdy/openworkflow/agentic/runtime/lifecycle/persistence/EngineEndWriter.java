package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineEnd;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.FlowEngineObserver;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceWriter;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinitionData;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceOperations;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * Records how a workflow ended in the transaction that deletes the engine's records of it (WP-109). Until then the
 * records show that it goes on, and afterwards nothing else would show how it ended: the registry is told in a transaction
 * of its own, before or after this one, and a crash can come in between. If the registry was told first, nothing is
 * recorded.
 */
@ApplicationScoped
@Typed(EngineEndWriter.class)
public class EngineEndWriter extends JpaInstanceWriter {

    @Inject DataSource registry;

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

    /** The data source hands out the connection of the transaction in progress. */
    private void record(String engineInstanceId, EngineEnd end, boolean cancelledIfRequested) {
        try (var connection = registry.getConnection(); var update = connection.prepareStatement("""
                update task.instance
                   set engine_end = case when ? and status = 'CANCEL_REQUESTED' then 'CANCELLED' else ? end
                 where engine_instance_id = ? and status not in ('COMPLETED', 'FAILED', 'CANCELLED')
                """)) {
            update.setBoolean(1, cancelledIfRequested);
            update.setString(2, end.name());
            update.setString(3, engineInstanceId);
            update.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the end of a workflow could not be recorded", unavailable);
        }
    }

    @Override
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    protected void doTransaction(Consumer<PersistenceInstanceOperations> operation, WorkflowDefinitionData definition) {
        super.doTransaction(operation, definition);
    }
}
