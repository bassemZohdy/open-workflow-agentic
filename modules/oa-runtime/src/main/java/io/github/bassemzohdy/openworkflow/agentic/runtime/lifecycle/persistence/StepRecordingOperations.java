package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Scope;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Step;
import io.quarkiverse.flow.persistence.jpa.CompletedTaskEntity;
import io.quarkiverse.flow.persistence.jpa.HashMappingInfoEntity;
import io.quarkiverse.flow.persistence.jpa.HashMappingInfoRepository;
import io.quarkiverse.flow.persistence.jpa.JPAHashMappingInfo;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceOperations;
import io.quarkiverse.flow.persistence.jpa.MetadataEntity;
import io.quarkiverse.flow.persistence.jpa.MetadataSupport;
import io.quarkiverse.flow.persistence.jpa.RetriedTaskEntity;
import io.quarkiverse.flow.persistence.jpa.TaskInfoEntity;
import io.quarkiverse.flow.persistence.jpa.TaskInfoKey;
import io.quarkiverse.flow.persistence.jpa.WorkflowInstanceEntity;
import io.quarkiverse.flow.persistence.jpa.WorkflowInstanceKey;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.marshaller.MarshallingUtils;
import io.serverlessworkflow.impl.marshaller.WorkflowBufferFactory;
import io.serverlessworkflow.impl.persistence.CompletedTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceWorkflowInfo;
import io.serverlessworkflow.impl.persistence.RetriedTaskInfo;
import io.serverlessworkflow.impl.persistence.hashing.HashFactory;
import io.serverlessworkflow.impl.persistence.hashing.HashIndex;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Records with each step where it belongs ({@code task.step_place}, V77_13), and reads the records of a workflow as a
 * {@link StepHistory}.
 *
 * <p>The pinned module cannot do three things that a workflow with a loop or a retry needs:
 * <ul>
 *   <li>It reads the steps by position alone, and fails if a position was passed twice.
 *   <li>It writes the start and the end of a retried step under the same key, which PostgreSQL refuses.
 *   <li>It reads all workflows of a definition in one stream, so one that cannot be restored stops all others.
 * </ul>
 */
public abstract class StepRecordingOperations extends JpaInstanceOperations {
    private static final Logger LOG = Logger.getLogger(StepRecordingOperations.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Inject DataSource dataSource;
    @Inject EntityManager entities;
    @Inject WorkflowBufferFactory buffers;
    @Inject HashFactory hashes;
    @Inject HashMappingInfoRepository hashedValues;

    @Override
    public void writeRetryTask(WorkflowContextData workflow, TaskContextData task) {
        if (startedRetry(workflow, task) != null) {
            return; // This retry was interrupted by a restart.
        }
        super.writeRetryTask(workflow, task);
        writePlace(workflow, task);
    }

    @Override
    public void writeCompletedTask(WorkflowContextData workflow, TaskContextData data) {
        TaskContext task = (TaskContext) data;
        if (workflow.instanceData() instanceof RestoredWorkflowInstance restored) {
            restored.completed(task);
        }
        RetriedTaskEntity started = task.isRetrying() ? startedRetry(workflow, task) : null;
        if (started != null) {
            entities.remove(started);
            entities.flush(); // Hibernate would insert the new record before it deletes this one.
        }
        super.writeCompletedTask(workflow, task);
        writePlace(workflow, task);
    }

    @Override
    public void removeProcessInstance(WorkflowContextData workflow) {
        super.removeProcessInstance(workflow);
        try (var c = dataSource.getConnection();
             var s = c.prepareStatement("delete from task.step_place where application_id = ? and workflow_id = ?")) {
            s.setString(1, workflow.definition().application().id());
            s.setString(2, workflow.instanceData().id());
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the places of workflow steps are unavailable", unavailable);
        }
    }

    private RetriedTaskEntity startedRetry(WorkflowContextData workflow, TaskContextData task) {
        return entities.find(TaskInfoEntity.class, TaskInfoKey.from(workflow, task)) instanceof RetriedTaskEntity started
                ? started : null;
    }

    /** Joins the writer's transaction, like all statements here. The writer has locked the workflow, so its records are ordered. */
    private void writePlace(WorkflowContextData workflow, TaskContextData task) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                insert into task.step_place (application_id, workflow_id, position, number, around, exports)
                values (?, ?, ?, ?, ?::jsonb, ?)
                on conflict (application_id, workflow_id, position, number)
                do update set record_order = default, around = excluded.around""")) {
            s.setString(1, workflow.definition().application().id());
            s.setString(2, workflow.instanceData().id());
            s.setString(3, task.position().jsonPointer());
            s.setInt(4, task.iteration());
            s.setString(5, JSON.writeValueAsString(StepHistory.around((TaskContext) task)));
            s.setBoolean(6, StepHistory.exports(task));
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the places of workflow steps are unavailable", unavailable);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A workflow that cannot be restored is left out and logged. The reconciler reports it as absent. */
    @Override
    public Stream<PersistenceWorkflowInfo> scanAll(String applicationId, WorkflowDefinition definition) {
        var id = definition.id();
        List<String> workflows = QuarkusTransaction.joiningExisting().call(() -> entities.createQuery("""
                        select x.key.instanceId from WorkflowInstanceEntity x where x.key.applicationId = ?1
                        and x.workflowNamespace = ?2 and x.workflowName = ?3 and x.workflowVersion = ?4
                        order by x.startedAt""", String.class)
                .setParameter(1, applicationId).setParameter(2, id.namespace()).setParameter(3, id.name())
                .setParameter(4, id.version()).getResultList());
        return workflows.stream().flatMap(workflow -> {
            try {
                return read(definition, new WorkflowInstanceKey(workflow, applicationId)).stream();
            } catch (UnrestorableStepsException refused) {
                LOG.errorf(refused, "Workflow %s of %s is not restored: %s", workflow, id, refused.getMessage());
                return Stream.empty();
            }
        });
    }

    /** @throws UnrestorableStepsException if the records do not say with certainty where the workflow was */
    @Override
    public Optional<PersistenceWorkflowInfo> readWorkflowInfo(WorkflowDefinition definition, String instanceId) {
        return read(definition, new WorkflowInstanceKey(instanceId, definition.application().id()));
    }

    /** Each workflow is read in a transaction of its own, so that a scan does not keep them all in memory. */
    private Optional<PersistenceWorkflowInfo> read(WorkflowDefinition definition, WorkflowInstanceKey key) {
        return QuarkusTransaction.joiningExisting().call(() -> {
            try {
                return Optional.ofNullable(entities.find(WorkflowInstanceEntity.class, key))
                        .map(workflow -> new Records(definition, workflow).read());
            } catch (PersistenceException | StoreUnavailableException | UnrestorableStepsException known) {
                throw known;
            } catch (RuntimeException unreadable) {
                throw new UnrestorableStepsException("its records cannot be read", unreadable);
            }
        });
    }

    /**
     * How many runs of each step are over, as its registered waits for an event show it. A run that timed out has no other
     * record. The last wait goes on if it can still be answered. It is over when its deadline has passed, or when its human
     * task was due and has no decision. With a rejection it goes on in any case, because that must have its effect.
     */
    private Map<String, Integer> waits(String applicationId, String workflowId) {
        Map<String, Integer> over = new HashMap<>();
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                select w.task_position, max(case when h.outcome is distinct from 'REJECT' and (d.deadline <= clock_timestamp()
                           or t.due_at <= clock_timestamp() and h.outcome is null) then w.iteration else w.iteration - 1 end)
                  from task.instance i
                  join inbox.wait_profile w on w.tenant = i.tenant and w.instance_id = i.id
                  join inbox.delivery d on d.tenant = w.tenant and d.instance_id = w.instance_id and d.wait_key = w.wait_key
                  left join human.task t on t.tenant = w.tenant and t.instance_id = w.instance_id and t.wait_key = w.wait_key
                  left join human.decision h on h.tenant = t.tenant and h.task_id = t.task_id
                 where i.engine_instance_id = ? and w.application_id = ?
                 group by w.task_position""")) {
            s.setString(1, workflowId);
            s.setString(2, applicationId);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    over.put(r.getString(1), r.getInt(2));
                }
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the waits of a workflow are unavailable", unavailable);
        }
        return over;
    }

    private record Run(String position, int number) {
    }

    private record Place(long order, List<Scope> around, boolean exports) {
    }

    /** The records of one workflow. */
    private final class Records {
        private final WorkflowDefinition definition;
        private final WorkflowInstanceEntity workflow;
        private final HashMappingCoordinator hashed;

        Records(WorkflowDefinition definition, WorkflowInstanceEntity workflow) {
            this.definition = definition;
            this.workflow = workflow;
            hashed = hashes.mapCoordinator(this::storedData, written -> { });
        }

        PersistenceWorkflowInfo read() {
            return new PersistenceWorkflowInfo(workflow.getInstanceId(), workflow.getStartedAt(), workflow.getInput(),
                    workflow.getStatus(), steps(), metadata(workflow));
        }

        private Map<String, PersistenceTaskInfo> steps() {
            Map<Run, Place> places = places();
            List<Step> steps = new ArrayList<>();
            for (TaskInfoEntity task : workflow.getTasks()) {
                Place place = places.get(new Run(task.jsonPointer(), task.iteration()));
                if (place == null) {
                    return stepsOfAnEarlierVersion();
                }
                if (definition.taskExecutor(task.jsonPointer()) == null) {
                    throw new UnrestorableStepsException("the definition has no step " + task.jsonPointer());
                }
                steps.add(new Step(task.jsonPointer(), task.iteration(), place.around(), place.exports(),
                        task instanceof CompletedTaskEntity, place.order(), () -> info(task)));
            }
            String application = workflow.getApplicationId();
            String id = workflow.getInstanceId();
            return new StepHistory(steps, () -> waits(application, id));
        }

        private Map<Run, Place> places() {
            Map<Run, Place> found = new HashMap<>();
            try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                    select position, number, record_order, around, exports from task.step_place
                    where application_id = ? and workflow_id = ?""")) {
                s.setString(1, workflow.getApplicationId());
                s.setString(2, workflow.getInstanceId());
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        found.put(new Run(r.getString(1), r.getInt(2)), new Place(r.getLong(3),
                                List.of(JSON.readValue(r.getString(4), Scope[].class)), r.getBoolean(5)));
                    }
                }
            } catch (SQLException unavailable) {
                throw new StoreUnavailableException("the places of workflow steps are unavailable", unavailable);
            } catch (JsonProcessingException unreadable) {
                throw new UnrestorableStepsException("the place of a step cannot be read", unreadable);
            }
            return found;
        }

        /** Without their places the steps can only be told apart by position, as the SDK does it. */
        private Map<String, PersistenceTaskInfo> stepsOfAnEarlierVersion() {
            Map<String, PersistenceTaskInfo> steps = new HashMap<>();
            for (TaskInfoEntity task : workflow.getTasks()) {
                if (!(task instanceof CompletedTaskEntity) || steps.put(task.jsonPointer(), info(task)) != null) {
                    throw new UnrestorableStepsException("step " + task.jsonPointer()
                            + " was repeated, and an earlier version of the runtime did not record in which round");
                }
            }
            return steps;
        }

        private PersistenceTaskInfo info(TaskInfoEntity task) {
            if (task instanceof CompletedTaskEntity completed) {
                return new CompletedTaskInfo(completed.getInstant(),
                        model(completed.getModelBytes(), completed.getModelHash()),
                        model(completed.getContextBytes(), completed.getContextHash()),
                        completed.isEndNode(), completed.getNextPosition(), completed.iteration(), metadata(completed));
            }
            return new RetriedTaskInfo(((RetriedTaskEntity) task).getRetryAttempt(), metadata(task));
        }

        private WorkflowModel model(byte[] raw, JPAHashMappingInfo hash) {
            return MarshallingUtils.readModel(buffers, bytes(raw, hash));
        }

        private Map<String, Object> metadata(MetadataSupport<?, ? extends MetadataEntity> owner) {
            Map<String, Object> metadata = new HashMap<>();
            owner.getMetadata().forEach(entry -> metadata.put(entry.getName(),
                    MarshallingUtils.readObject(buffers, bytes(entry.getRawValue(), entry.getHashValue()))));
            return metadata;
        }

        /** The pinned module stores larger values once for each workflow, and refers to them by their hash. */
        private byte[] bytes(byte[] raw, JPAHashMappingInfo hash) {
            return raw != null ? raw : hashed.readBytes(workflow.getInstanceId(), hash.getHashItem(), hash.getHashIndex())
                    .orElseThrow(() -> new UnrestorableStepsException("stored data is missing"));
        }

        private Map<String, Map<HashIndex, byte[]>> storedData(String id) {
            return hashedValues.stream("instance = ?1", id).collect(Collectors.groupingBy(entry -> entry.getKey().key(),
                    Collectors.toMap(entry -> hashes.indexFromString(entry.getId()), HashMappingInfoEntity::getData)));
        }
    }
}
