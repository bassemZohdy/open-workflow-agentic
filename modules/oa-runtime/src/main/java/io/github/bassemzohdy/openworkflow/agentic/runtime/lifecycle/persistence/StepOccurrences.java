package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Scope;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;

/**
 * Tells apart the runs of a step that the definition asks for, and only these. A loop, or a step that leads back to an
 * earlier one, asks for another run. A retry and a restart do not: they repeat a run that did not come to its end.
 *
 * <p>The engine's number of a run does not serve for this, because it counts each attempt. This one counts how often the step
 * has completed before in the same pass and in the same attempt of everything around it. The number of an attempt itself is
 * left out. So the second attempt of a {@code try} finds the calls of the first one.
 */
@ApplicationScoped
public class StepOccurrences {
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Where a step is in relation to one that runs later.
     *
     * @param position the position of the earlier step
     * @param shared   how many lists of steps contain both, apart from that of the workflow itself
     * @param caught   whether the later step handles a failure of the {@code try} that contains the earlier one
     * @param inside   the lists around the earlier step only, from the outside in, without that {@code try}. Each of them
     *                 runs once in the list around it
     */
    public record Earlier(String position, int shared, boolean caught, List<Around> inside) {
        public Earlier {
            inside = List.copyOf(inside);
        }
    }

    /** A step with a list inside, and which part of it the list is. */
    public record Around(String step, String part) {
    }

    @Inject DataSource dataSource;

    /**
     * Called while the step runs. All steps before it are recorded by then.
     *
     * @throws IllegalStateException if the workflow has no records, so that this cannot be known
     */
    public String of(WorkflowContext workflow, TaskContext step) {
        String application = workflow.definition().application().id();
        String id = workflow.instanceData().id();
        List<Scope> around = StepHistory.around(step);
        var encoder = new CanonicalEncoder("oa.step.occurrence.v1");
        try (var c = dataSource.getConnection()) {
            requireRecords(c, application, id);
            for (int i = 0; i < around.size(); i++) {
                encode(encoder, c, application, id, around, i);
            }
            String position = step.position().jsonPointer();
            encoder.text(position).number(completed(c, application, id, position, step.iteration(), around));
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the records of workflow steps are unavailable", unavailable);
        }
        return "so1-" + CanonicalEncoder.sha256Hex(encoder.toBytes());
    }

    /** What {@link #of} said about the run of an earlier step that belongs to this run of the later one. */
    public String of(WorkflowContext workflow, TaskContext later, Earlier earlier) {
        String application = workflow.definition().application().id();
        String id = workflow.instanceData().id();
        List<Scope> around = new ArrayList<>(StepHistory.around(later).subList(0, earlier.shared() + (earlier.caught() ? 1 : 0)));
        if (earlier.caught()) {
            around.add(around.removeLast().attempt());
        }
        var encoder = new CanonicalEncoder("oa.step.occurrence.v1");
        try (var c = dataSource.getConnection()) {
            requireRecords(c, application, id);
            for (int i = 0; i < around.size(); i++) {
                encode(encoder, c, application, id, around, i);
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the records of workflow steps are unavailable", unavailable);
        }
        earlier.inside().forEach(list -> encoder.text(list.step()).number(0).text(list.part()).number(0));
        encoder.text(earlier.position()).number(0);
        return "so1-" + CanonicalEncoder.sha256Hex(encoder.toBytes());
    }

    private static void encode(CanonicalEncoder encoder, Connection c, String application, String id, List<Scope> around, int i)
            throws SQLException {
        Scope list = around.get(i);
        encoder.text(list.step()).number(completed(c, application, id, list.step(), list.run(), around.subList(0, i)))
                .text(list.part()).number(list.isAttempt() ? 0 : list.pass());
    }

    private static void requireRecords(Connection c, String application, String id) throws SQLException {
        try (var s = c.prepareStatement(
                "select 1 from public.workflowinstanceentity where applicationid = ? and instanceid = ?")) {
            s.setString(1, application);
            s.setString(2, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw new IllegalStateException("the workflow has no records of its steps");
                }
            }
        }
    }

    /** How many runs of the step before this one have completed in the same lists. A type of 1 is a completed step. */
    private static long completed(Connection c, String application, String id, String position, int run, List<Scope> around)
            throws SQLException {
        try (var s = c.prepareStatement("""
                select count(*) from task.step_place p
                  join public.taskinfoentity t on t.applicationid = p.application_id and t.workflowinstanceid = p.workflow_id
                       and t.jsonpointer = p.position and t.iteration = p.number and t.task_type = 1
                 where p.application_id = ? and p.workflow_id = ? and p.position = ? and p.number < ? and p.around = ?::jsonb""")) {
            s.setString(1, application);
            s.setString(2, id);
            s.setString(3, position);
            s.setInt(4, run);
            s.setString(5, JSON.writeValueAsString(around));
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
