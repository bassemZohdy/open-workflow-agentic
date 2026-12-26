package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.marshaller.MarshallingUtils;
import io.serverlessworkflow.impl.marshaller.WorkflowBufferFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;

/** The answers to calls of running workflows ({@code effect.reply}, V77_20). They are deleted with the workflow's records. */
@ApplicationScoped
public class EffectReplies {

    @Inject DataSource dataSource;
    @Inject WorkflowBufferFactory buffers;

    /** The first answer stays. Nothing is stored for a workflow that has ended, because nothing would delete it. */
    public void store(EffectKey key, WorkflowContext workflow, WorkflowModel output) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                insert into effect.reply (thread_name, node_id, idempotency_key, output, application_id, workflow_id)
                select ?, ?, ?, ?, applicationid, instanceid from public.workflowinstanceentity
                 where applicationid = ? and instanceid = ? for key share
                on conflict do nothing""")) {
            bind(s, key);
            s.setBytes(4, MarshallingUtils.writeModel(buffers, output));
            s.setString(5, workflow.definition().application().id());
            s.setString(6, workflow.instanceData().id());
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the answers of services are unavailable", unavailable);
        }
    }

    public Optional<WorkflowModel> find(EffectKey key) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement(
                "select output from effect.reply where thread_name = ? and node_id = ? and idempotency_key = ?")) {
            bind(s, key);
            try (var r = s.executeQuery()) {
                return r.next() ? Optional.of(MarshallingUtils.readModel(buffers, r.getBytes(1))) : Optional.empty();
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the answers of services are unavailable", unavailable);
        }
    }

    private static void bind(PreparedStatement s, EffectKey key) throws SQLException {
        s.setString(1, key.threadId().value());
        s.setString(2, key.nodeId());
        s.setString(3, key.idempotencyKey());
    }
}
