package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Failure;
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
import io.serverlessworkflow.api.types.WaitTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowError;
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
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Records with each step where it belongs ({@code task.step_place}, V77_13), and reads the records of a workflow as a
 * {@link StepHistory}.
 *
 * <p>It also records each failure that a workflow handles ({@code task.handled_failure}, V77_19), see
 * {@link RecordedTryExecutor}, and when each {@code wait} ends ({@code task.pause}, V77_28), see {@link RecordedWaitExecutor}.
 * So it does with the time limits of steps ({@code task.time_limit}, V77_29), see {@link TimeLimits}.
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
    /** PostgreSQL cannot store every character that a service can answer with. */
    private static final ObjectWriter ASCII = JSON.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);

    @Inject DataSource dataSource;
    @Inject WorkflowHolders holders;
    @Inject EntityManager entities;
    @Inject WorkflowBufferFactory buffers;
    @Inject HashFactory hashes;
    @Inject HashMappingInfoRepository hashedValues;
    @Inject StepApprovals approvals;

    private final Map<WorkflowDefinition, DefinitionContent> contents = new ConcurrentHashMap<>();

    @Override
    public void writeInstanceData(WorkflowContextData workflow) {
        super.writeInstanceData(workflow);
        WorkflowDefinition definition = (WorkflowDefinition) workflow.definition();
        recordDefinition(definition.application().id(), workflow.instanceData().id(), content(definition),
                approvals(definition));
    }

    private Map<String, String> approvals(WorkflowDefinition definition) {
        var id = definition.id();
        return approvals.of(id.namespace() + "/" + id.name(), id.version());
    }

    private DefinitionContent content(WorkflowDefinition definition) {
        return contents.computeIfAbsent(definition, one -> DefinitionContent.of(one.workflow()));
    }

    private void recordDefinition(String application, String workflow, DefinitionContent definition,
                                  Map<String, String> approved) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                with content as (insert into task.definition_content (digest, content) values (?, ?) on conflict do nothing)
                insert into task.running_definition as known (application_id, workflow_id, digest, approvals)
                values (?, ?, ?, ?::jsonb) on conflict (application_id, workflow_id)
                do update set approvals = excluded.approvals where known.approvals is distinct from excluded.approvals""")) {
            s.setString(1, definition.digest());
            s.setString(2, definition.json());
            s.setString(3, application);
            s.setString(4, workflow);
            s.setString(5, definition.digest());
            s.setString(6, JSON.writeValueAsString(approved));
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the definitions of running workflows are unavailable", unavailable);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * A workflow does not go on with a definition that says something else than the one it began with. For one that began before
     * V77.22 nothing is recorded. It counts as unchanged now, and from now on it is not to change either.
     *
     * <p>The same holds for the approvals of its steps (V77.30): without one, an interrupted call would be made again without
     * its key. More of them do no harm.
     */
    private void requireSameDefinition(WorkflowDefinition definition, WorkflowInstanceKey workflow) {
        DefinitionContent now = content(definition);
        Map<String, String> approved = approvals(definition);
        String began = null;
        Map<String, String> relied = null;
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                select content, approvals from task.running_definition join task.definition_content using (digest)
                 where application_id = ? and workflow_id = ?""")) {
            s.setString(1, workflow.getApplicationId());
            s.setString(2, workflow.getInstanceId());
            try (var r = s.executeQuery()) {
                if (r.next()) {
                    began = r.getString(1);
                    relied = r.getString(2) == null ? null : JSON.readValue(r.getString(2), new TypeReference<>() { });
                }
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the definitions of running workflows are unavailable", unavailable);
        } catch (JsonProcessingException unreadable) {
            throw new UnrestorableStepsException("the approvals of its steps cannot be read: " + unreadable.getOriginalMessage());
        }
        if (began != null && !now.saysTheSameAs(began)) {
            throw new UnrestorableStepsException("its definition has other content now than when it began, under the same version. "
                    + "Deploy the former content under this version again, and the new one under a new version");
        }
        if (approved.equals(relied)) {
            return;
        }
        List<String> missing = relied == null ? List.of() : relied.entrySet().stream()
                .filter(step -> !step.getValue().equals(approved.get(step.getKey())))
                .map(step -> step.getKey() + " (" + step.getValue() + ")").sorted().toList();
        if (!missing.isEmpty()) {
            throw new UnrestorableStepsException("its steps do not have the approval that they had when it began: "
                    + String.join(", ", missing) + ". Approve them again in agentic.effects.calls. With a replay-window of zero "
                    + "no call is repeated");
        }
        recordDefinition(workflow.getApplicationId(), workflow.getInstanceId(), now, approved);
    }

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
        if (task.task() instanceof WaitTask) {
            delete("pause", workflow, task);
        }
        if (TimeLimits.areKept(task)) {
            delete("time_limit", workflow, task);
        }
    }

    @Override
    public void removeProcessInstance(WorkflowContextData workflow) {
        super.removeProcessInstance(workflow);
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                with failures as (delete from task.handled_failure where application_id = ? and workflow_id = ?),
                     replies as (delete from effect.reply where application_id = ? and workflow_id = ?),
                     definition as (delete from task.running_definition where application_id = ? and workflow_id = ?),
                     pauses as (delete from task.pause where application_id = ? and workflow_id = ?),
                     limits as (delete from task.time_limit where application_id = ? and workflow_id = ?)
                delete from task.step_place where application_id = ? and workflow_id = ?""")) {
            for (int i = 0; i < 12; i += 2) {
                s.setString(i + 1, workflow.definition().application().id());
                s.setString(i + 2, workflow.instanceData().id());
            }
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the places of workflow steps are unavailable", unavailable);
        }
    }

    /**
     * The first record of a failure stays, because the steps that handle it are recorded after it. Only the time of the next
     * attempt is added. A workflow without records, as the configuration can have it, gets none here either.
     */
    public void writeHandledFailure(WorkflowContextData workflow, TaskContextData attempted, int attempt, WorkflowError error,
                             Instant nextAttempt) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                insert into task.handled_failure
                       (application_id, workflow_id, position, number, attempt, around, error, next_attempt_at)
                select applicationid, instanceid, ?, ?, ?, ?::jsonb, ?, ? from public.workflowinstanceentity
                 where applicationid = ? and instanceid = ?
                on conflict (application_id, workflow_id, position, number, attempt)
                do update set next_attempt_at = excluded.next_attempt_at""")) {
            s.setString(1, attempted.position().jsonPointer());
            s.setInt(2, attempted.iteration());
            s.setInt(3, attempt);
            s.setString(4, JSON.writeValueAsString(StepHistory.around((TaskContext) attempted)));
            s.setString(5, ASCII.writeValueAsString(new StoredError(error)));
            s.setObject(6, nextAttempt == null ? null : nextAttempt.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
            s.setString(7, workflow.definition().application().id());
            s.setString(8, workflow.instanceData().id());
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the handled failures of workflows are unavailable", unavailable);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The first record of a run stays, because after a restart the same run begins again. A workflow without records, as the
     * configuration can have it, gets none here either.
     *
     * @return when the pause ends
     */
    public Instant writePause(WorkflowContextData workflow, TaskContextData pause, Instant end) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                insert into task.pause as known (application_id, workflow_id, position, around, ends_at)
                select applicationid, instanceid, ?, ?::jsonb, ? from public.workflowinstanceentity
                 where applicationid = ? and instanceid = ?
                on conflict (application_id, workflow_id, position) do update set around = excluded.around,
                   ends_at = case when known.around = excluded.around then known.ends_at else excluded.ends_at end
                returning ends_at""")) {
            s.setString(1, pause.position().jsonPointer());
            s.setString(2, JSON.writeValueAsString(StepHistory.around((TaskContext) pause)));
            s.setObject(3, end.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
            s.setString(4, workflow.definition().application().id());
            s.setString(5, workflow.instanceData().id());
            try (var r = s.executeQuery()) {
                return r.next() ? r.getObject(1, OffsetDateTime.class).toInstant() : end;
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the pauses of workflows are unavailable", unavailable);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The next run of the step, in the same list, begins a new one. */
    private void delete(String table, WorkflowContextData workflow, TaskContextData step) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement(
                "delete from task." + table + " where application_id = ? and workflow_id = ? and position = ?")) {
            s.setString(1, workflow.definition().application().id());
            s.setString(2, workflow.instanceData().id());
            s.setString(3, step.position().jsonPointer());
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the times of workflow steps are unavailable", unavailable);
        }
    }

    /** As for a pause, the first record of a run stays. {@link TimeLimits} has read it. */
    public void writeTimeLimit(WorkflowContextData workflow, TaskContextData step, TimeLimits.Kind kind, Instant end) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                insert into task.time_limit as known (application_id, workflow_id, position, kind, around, ends_at)
                select applicationid, instanceid, ?, ?, ?::jsonb, ? from public.workflowinstanceentity
                 where applicationid = ? and instanceid = ?
                on conflict (application_id, workflow_id, position, kind)
                do update set around = excluded.around, ends_at = excluded.ends_at where known.around <> excluded.around""")) {
            s.setString(1, step.position().jsonPointer());
            s.setString(2, kind.name());
            s.setString(3, JSON.writeValueAsString(StepHistory.around((TaskContext) step)));
            s.setObject(4, end.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
            s.setString(5, workflow.definition().application().id());
            s.setString(6, workflow.instanceData().id());
            s.executeUpdate();
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the time limits of workflow steps are unavailable", unavailable);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Whether the workflow has begun to handle the failure of an attempt around this step. */
    final boolean isInFailedAttempt(WorkflowContextData workflow, TaskContextData step) {
        List<Scope> attempts = StepHistory.attempts((TaskContext) step);
        if (attempts.isEmpty()) {
            return false;
        }
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                select 1 from task.handled_failure f
                  join unnest(?::text[], ?::integer[], ?::integer[]) as a(position, number, attempt)
                    on a.position = f.position and a.number = f.number and a.attempt = f.attempt
                 where f.application_id = ? and f.workflow_id = ? limit 1""")) {
            s.setArray(1, c.createArrayOf("text", attempts.stream().map(Scope::step).toArray()));
            s.setArray(2, c.createArrayOf("integer", attempts.stream().map(Scope::run).toArray()));
            s.setArray(3, c.createArrayOf("integer", attempts.stream().map(Scope::pass).toArray()));
            s.setString(4, workflow.definition().application().id());
            s.setString(5, workflow.instanceData().id());
            try (var r = s.executeQuery()) {
                return r.next();
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the handled failures of workflows are unavailable", unavailable);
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

    /**
     * Without the workflows that another process holds. One that cannot be restored is left out and logged. The reconciler
     * reports it as absent.
     */
    @Override
    public Stream<PersistenceWorkflowInfo> scanAll(String applicationId, WorkflowDefinition definition) {
        var id = definition.id();
        List<String> workflows = QuarkusTransaction.joiningExisting().call(() -> entities.createQuery("""
                        select x.key.instanceId from WorkflowInstanceEntity x where x.key.applicationId = ?1
                        and x.workflowNamespace = ?2 and x.workflowName = ?3 and x.workflowVersion = ?4
                        order by x.startedAt""", String.class)
                .setParameter(1, applicationId).setParameter(2, id.namespace()).setParameter(3, id.name())
                .setParameter(4, id.version()).getResultList());
        return workflows.stream().filter(workflow -> holders.mayRestore(applicationId, workflow)).flatMap(workflow -> {
            try {
                return read(definition, new WorkflowInstanceKey(workflow, applicationId)).stream();
            } catch (UnrestorableStepsException refused) {
                WorkflowLog.aboutEngine(workflow, null,
                        () -> LOG.errorf(refused, "Workflow %s of %s is not restored: %s", workflow, id, refused.getMessage()));
                holders.notRestored(workflow);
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
                WorkflowInstanceEntity workflow = entities.find(WorkflowInstanceEntity.class, key);
                if (workflow == null) {
                    return Optional.<PersistenceWorkflowInfo>empty();
                }
                requireSameDefinition(definition, key);
                return Optional.of(new Records(definition, workflow).read());
            } catch (PersistenceException | StoreUnavailableException | UnrestorableStepsException known) {
                throw known;
            } catch (RuntimeException unreadable) {
                throw new UnrestorableStepsException("its records cannot be read", unreadable);
            }
        });
    }

    /**
     * Reads the registered waits for an event. A run that timed out has no other record. The last wait goes on if it can still be answered. It is over when its deadline has passed, or when its human
     * task was due and has no decision. With a rejection it goes on in any case, because that must have its effect.
     */
    private StepHistory.Waits waits(String applicationId, String workflowId) {
        Map<String, Integer> over = new HashMap<>();
        Set<String> open = new HashSet<>();
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                select w.task_position, max(case when h.outcome is distinct from 'REJECT' and (d.deadline <= clock_timestamp()
                           or t.due_at <= clock_timestamp() and h.outcome is null) then w.iteration else w.iteration - 1 end),
                       max(w.iteration)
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
                    if (r.getInt(2) < r.getInt(3)) {
                        open.add(r.getString(1));
                    }
                }
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the waits of a workflow are unavailable", unavailable);
        }
        return new StepHistory.Waits(over, open);
    }

    /** The SDK's error, in a form of our own, so that a new version of the SDK does not change what is stored. */
    private record StoredError(String type, int status, String instance, String title, String detail) {
        StoredError(WorkflowError error) {
            this(error.type(), error.status(), error.instance(), error.title(), error.detail());
        }

        WorkflowError error() {
            return new WorkflowError(type, status, instance, title, detail);
        }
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
            return new StepHistory(steps, failures(), timeLimits(), () -> waits(application, id));
        }

        private List<Failure> failures() {
            List<Failure> found = new ArrayList<>();
            try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                    select position, number, attempt, around, error, next_attempt_at, record_order from task.handled_failure
                    where application_id = ? and workflow_id = ?""")) {
                s.setString(1, workflow.getApplicationId());
                s.setString(2, workflow.getInstanceId());
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        var next = r.getObject(6, OffsetDateTime.class);
                        found.add(new Failure(r.getString(1), r.getInt(2), r.getInt(3),
                                List.of(JSON.readValue(r.getString(4), Scope[].class)),
                                JSON.readValue(r.getString(5), StoredError.class).error(),
                                next == null ? null : next.toInstant(), r.getLong(7)));
                    }
                }
            } catch (SQLException unavailable) {
                throw new StoreUnavailableException("the handled failures of workflows are unavailable", unavailable);
            } catch (JsonProcessingException unreadable) {
                throw new UnrestorableStepsException("a handled failure cannot be read", unreadable);
            }
            return found;
        }

        private List<StepHistory.TimeLimit> timeLimits() {
            List<StepHistory.TimeLimit> found = new ArrayList<>();
            try (var c = dataSource.getConnection(); var s = c.prepareStatement(
                    "select position, kind, around, ends_at from task.time_limit where application_id = ? and workflow_id = ?")) {
                s.setString(1, workflow.getApplicationId());
                s.setString(2, workflow.getInstanceId());
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        found.add(new StepHistory.TimeLimit(r.getString(1), TimeLimits.Kind.valueOf(r.getString(2)),
                                List.of(JSON.readValue(r.getString(3), Scope[].class)),
                                r.getObject(4, OffsetDateTime.class).toInstant()));
                    }
                }
            } catch (SQLException unavailable) {
                throw new StoreUnavailableException("the time limits of workflow steps are unavailable", unavailable);
            } catch (JsonProcessingException unreadable) {
                throw new UnrestorableStepsException("the time limit of a step cannot be read", unreadable);
            }
            return found;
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
