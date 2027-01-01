package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowStatus;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The workflows that this process has, but has not started: restored after a restart, taken over, or prepared for their first
 * start. Since SDK 7.35.4 the engine knows a workflow only from its start on. The reconciler has to find them before that,
 * because it decides whether and when they go on (ADR 0019).
 *
 * <p>A workflow leaves this registry when it is started or ended. An application that is discarded with workflows that were
 * never started stays referenced, which matters to tests only: a runtime has one application for its whole life.
 */
public final class HeldWorkflows {

    /** By identity: two applications of one process can have equal definitions. */
    private static final Map<WorkflowDefinition, Map<String, WorkflowInstance>> HELD = new IdentityHashMap<>();

    private HeldWorkflows() {
    }

    /** Holds a workflow that was not started. To be called with the lock of its definition if another thread could add it too. */
    public static void hold(WorkflowDefinition definition, WorkflowInstance workflow) {
        synchronized (HELD) {
            HELD.computeIfAbsent(definition, __ -> new LinkedHashMap<>()).put(String.valueOf(workflow.id()), workflow);
        }
    }

    /** The workflow with this id, whether it is started or not. */
    public static Optional<WorkflowInstance> find(WorkflowDefinition definition, String id) {
        return definition.activeInstance(id)
                .or(() -> held(definition, id))
                // It was started between the two looks.
                .or(() -> definition.activeInstance(id));
    }

    /** The ids of all workflows of the definition, whether they are started or not. */
    public static List<String> ids(WorkflowDefinition definition) {
        // The held ones first: one that is started in between is then in both lists, and not in none.
        List<String> ids = new ArrayList<>();
        synchronized (HELD) {
            Map<String, WorkflowInstance> held = HELD.get(definition);
            if (held != null) {
                held.values().removeIf(workflow -> workflow.status() != WorkflowStatus.PENDING);
                ids.addAll(held.keySet());
                forgetEmpty(definition, held);
            }
        }
        definition.activeInstances().stream().map(workflow -> String.valueOf(workflow.id()))
                .filter(id -> !ids.contains(id)).forEach(ids::add);
        return List.copyOf(ids);
    }

    /** To be called after a start. A workflow whose start failed before it began is still held. */
    public static void started(WorkflowDefinition definition, String id) {
        held(definition, id);
    }

    /** To be called when the workflow was ended without a start. */
    static void release(WorkflowDefinition definition, String id) {
        synchronized (HELD) {
            Map<String, WorkflowInstance> held = HELD.get(definition);
            if (held != null) {
                held.remove(id);
                forgetEmpty(definition, held);
            }
        }
    }

    private static Optional<WorkflowInstance> held(WorkflowDefinition definition, String id) {
        synchronized (HELD) {
            Map<String, WorkflowInstance> held = HELD.get(definition);
            WorkflowInstance workflow = held == null ? null : held.get(id);
            if (workflow == null) {
                return Optional.empty();
            }
            if (workflow.status() == WorkflowStatus.PENDING) {
                return Optional.of(workflow);
            }
            held.remove(id);
            forgetEmpty(definition, held);
            return Optional.empty();
        }
    }

    private static void forgetEmpty(WorkflowDefinition definition, Map<String, WorkflowInstance> held) {
        if (held.isEmpty()) {
            HELD.remove(definition);
        }
    }
}
