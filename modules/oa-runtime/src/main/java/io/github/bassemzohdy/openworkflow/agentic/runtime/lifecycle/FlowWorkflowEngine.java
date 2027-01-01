package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CancellableRestoredWorkflowInstance;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.HeldWorkflows;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.InterruptedStart;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.RestoredWorkflowInstance;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.UnrestorableStepsException;
import io.quarkiverse.flow.persistence.common.FlowPersistenceConfig;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowDefinitionId;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * The Quarkus Flow adapter of {@link WorkflowEngine}. It executes the pinned definition with
 * {@code definition.instance(input)} and {@code start()}, as spike WP-003 used them. Flow ships no instance API of its
 * own, so start, query, resume and cancel are ours (ADR 0019); this class is the only place that calls Flow for them.
 */
@ApplicationScoped
public class FlowWorkflowEngine implements WorkflowEngine {

    private static final Logger LOG = Logger.getLogger(FlowWorkflowEngine.class);
    private static final int MAX_PENDING_STARTS = 1024;
    private static final ReferenceQueue<WorkflowInstance> START_QUEUE = new ReferenceQueue<>();
    private static final java.util.Set<StartIdentity> START_CLAIMS = new HashSet<>();

    @Inject
    WorkflowApplication application;
    /** Not known to an explicit binding. */
    @Inject
    FlowPersistenceConfig persistence;

    @Inject
    JpaInstanceReader records;

    public FlowWorkflowEngine() { }
    /** Explicit application binding for isolated runtimes; CDI keeps the existing injected application. */
    public FlowWorkflowEngine(WorkflowApplication application) { this.application=java.util.Objects.requireNonNull(application); }

    @Override
    public boolean hasDefinition(DefinitionRef definition) {
        return definition(definition).isPresent();
    }

    @Override
    public Optional<Duration> timeLimit(DefinitionRef definition) {
        return definition(definition).flatMap(held -> WorkflowTimeLimit.of(held.workflow()));
    }

    @Override
    public EngineLaunch prepare(DefinitionRef definition, Map<String, Object> input) {
        WorkflowDefinition pinned = definition(definition).orElseThrow(
                () -> new IllegalStateException("definition is not held by the engine"));
        WorkflowInstance instance = pinned.instance(input);
        HeldWorkflows.hold(pinned, instance);
        String engineInstanceId = String.valueOf(instance.id());
        return new EngineLaunch() {
            @Override
            public String engineInstanceId() {
                return engineInstanceId;
            }

            @Override
            public void start() {
                // start() returns a future that completes when the instance completes or waits. We do not wait for it.
                boolean started = startPending(instance);
                HeldWorkflows.started(pinned, engineInstanceId);
                if (!started) throw new IllegalStateException("prepared engine instance is no longer pending");
            }

            @Override
            public boolean discard() {
                // prepare() holds a PENDING Flow instance. If the registry write loses a cancellation race,
                // end that still-pending instance so it is not left unregistered in Flow.
                return endPending(pinned, instance);
            }
        };
    }

    @Override
    public boolean prepareAgain(DefinitionRef definition, String engineInstanceId, Map<String, Object> input) {
        return hasRecords(definition) && definition(definition)
                .filter(pinned -> InterruptedStart.prepare(pinned, engineInstanceId, input)).isPresent();
    }

    /** Without records, nothing shows whether the engine has begun a workflow. They can be turned off per definition. */
    private boolean hasRecords(DefinitionRef definition) {
        return persistence != null && !persistence.excludeWorkflows().orElse(List.of())
                .contains(String.join(":", definition.namespace(), definition.name(), definition.version()));
    }

    @Override
    public Optional<ActiveInstance> activeInstance(DefinitionRef definition, String engineInstanceId) {
        return definition(definition)
                .flatMap(pinned -> HeldWorkflows.find(pinned, engineInstanceId))
                .map(instance -> new ActiveInstance(engineInstanceId, status(instance)));
    }

    @Override
    public List<String> activeInstanceIds(DefinitionRef definition) {
        return definition(definition)
                .map(HeldWorkflows::ids)
                .orElse(List.of());
    }

    @Override
    public List<DefinitionRef> definitions() {
        List<DefinitionRef> refs = new java.util.ArrayList<>();
        for (WorkflowDefinition pinned : application.workflowDefinitions().values()) {
            WorkflowDefinitionId id = pinned.id();
            try {
                refs.add(new DefinitionRef(id.namespace() + "/" + id.name(), id.version()));
            } catch (IllegalArgumentException notAPlatformDefinition) {
                // Definitions outside the platform's naming rule are not held by the lifecycle.
                LOG.debugf("definition %s is outside the lifecycle naming rule", id);
            }
        }
        return List.copyOf(refs);
    }

    @Override
    public boolean startRestored(DefinitionRef definition, String engineInstanceId) {
        Optional<WorkflowInstance> instance = definition(definition).flatMap(pinned -> HeldWorkflows.find(pinned, engineInstanceId));
        if (instance.orElse(null) instanceof RestoredWorkflowInstance restored) {
            restored.prepare();
        }
        boolean started = instance.isPresent() && startPending(instance.get());
        definition(definition).ifPresent(pinned -> HeldWorkflows.started(pinned, engineInstanceId));
        return started;
    }

    @Override
    public boolean cancel(DefinitionRef definition, String engineInstanceId) {
        return definition(definition).flatMap(pinned -> HeldWorkflows.find(pinned, engineInstanceId))
                .map(WorkflowInstance::cancel)
                .orElse(false);
    }

    @Override
    public boolean end(DefinitionRef definition, String engineInstanceId) {
        WorkflowDefinition pinned = definition(definition).orElse(null);
        if (pinned == null) return false;
        WorkflowInstance held = HeldWorkflows.find(pinned, engineInstanceId).orElse(null);
        // This one can be cancelled before its start. If that fails, its records are still there, and the next request repeats it.
        if (held instanceof CancellableRestoredWorkflowInstance) return false;
        if (held != null) return endPending(pinned, held);
        RestoredWorkflowInstance.end(pinned, engineInstanceId);
        return true;
    }

    @Override
    public boolean restore(DefinitionRef definition, String engineInstanceId) {
        WorkflowDefinition pinned = definition(definition).orElse(null);
        if (pinned == null || records == null) return false;
        try {
            return records.find(pinned, engineInstanceId).isPresent();
        } catch (UnrestorableStepsException refused) {
            WorkflowLog.aboutEngine(engineInstanceId, null,
                    () -> LOG.errorf(refused, "Workflow %s of %s is not restored: %s", engineInstanceId, pinned.id(),
                            refused.getMessage()));
            return false;
        }
    }

    @Override
    public void abandon(DefinitionRef definition, String engineInstanceId) {
        definition(definition).ifPresent(pinned -> HeldWorkflows.find(pinned, engineInstanceId).ifPresent(held -> {
            if (!endPending(pinned, held)) held.cancel();
        }));
    }

    private static boolean endPending(WorkflowDefinition definition, WorkflowInstance held) {
        return ifPending(held, () -> RestoredWorkflowInstance.end(definition, String.valueOf(held.id())));
    }

    static boolean startPending(WorkflowInstance instance) {
        return ifPending(instance, instance::start);
    }

    /**
     * Starts or ends an instance that was not started. Prevents that one SDK instance is started or ended twice at the same
     * time, without blocking cancellation on a slow start.
     */
    private static boolean ifPending(WorkflowInstance instance, Runnable action) {
        java.util.Objects.requireNonNull(instance);
        var identity = new StartIdentity(instance, null);
        synchronized (START_CLAIMS) {
            StartIdentity collected;
            while ((collected = (StartIdentity) START_QUEUE.poll()) != null) START_CLAIMS.remove(collected);
            if (START_CLAIMS.contains(identity) || START_CLAIMS.size() >= MAX_PENDING_STARTS) return false;
            START_CLAIMS.add(new StartIdentity(instance, START_QUEUE));
        }
        boolean invoked = false;
        try {
            if (instance.status() != WorkflowStatus.PENDING) return false;
            invoked = true;
            action.run();
            return true;
        } finally {
            boolean release = !invoked;
            // A thrown or asynchronous start may have entered work without changing status. Do not retry it blindly.
            if (invoked) try { release = instance.status() != WorkflowStatus.PENDING; }
            catch (RuntimeException unavailable) { /* Retain the weak claim while status is unknown. */ }
            if (release) synchronized (START_CLAIMS) { START_CLAIMS.remove(identity); }
        }
    }

    private static final class StartIdentity extends WeakReference<WorkflowInstance> {
        private final int hash;
        StartIdentity(WorkflowInstance instance, ReferenceQueue<WorkflowInstance> queue) {
            super(instance, queue); hash = System.identityHashCode(instance);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof StartIdentity identity)) return false;
            WorkflowInstance value = get(); return value != null && value == identity.get();
        }
    }

    private static EngineStatus status(WorkflowInstance instance) {
        return EngineStatus.valueOf(instance.status().name());
    }

    private Optional<WorkflowDefinition> definition(DefinitionRef definition) {
        return Optional.ofNullable(application.workflowDefinitions().get(
                new WorkflowDefinitionId(definition.namespace(), definition.name(), definition.version())));
    }
}
