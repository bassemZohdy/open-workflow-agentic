package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.cloudevents.CloudEvent;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.ListenTaskConfiguration.ListenAndReadAs;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowModelFactory;
import io.serverlessworkflow.impl.events.CloudEventPredicate;
import io.serverlessworkflow.impl.events.ModelAwareCloudEventPredicate;
import io.serverlessworkflow.impl.events.TypeEventRegistration;

/** Decides about events as the engine's own consumers and its listen steps do. */
final class EventFilters {

    private EventFilters() {
    }

    /**
     * Whether the event matches the filter, and the step can read it.
     *
     * @throws RuntimeException the event has data that the filter or the step cannot read
     */
    static boolean accepts(TypeEventRegistration filter, CloudEvent event) {
        WorkflowContext workflow = filter.workflow();
        TaskContext task = filter.task();
        if (!filter.predicate().test(event, workflow, task)) {
            return false;
        }
        WorkflowModel model = filter.hasModelAwareCorrelation() ? models(filter).from(event) : null;
        for (CloudEventPredicate correlation : filter.correlationPredicates()) {
            boolean related = correlation instanceof ModelAwareCloudEventPredicate aware
                    ? aware.test(model, workflow, task) : correlation.test(event, workflow, task);
            if (!related) {
                return false;
            }
        }
        requireReadable(filter, event);
        return true;
    }

    /**
     * The step reads the event only when it gets it. If that fails, the step can neither go on nor get another event, so this
     * tries it before.
     *
     * @throws RuntimeException the step cannot read the data of the event
     */
    static void requireReadable(TypeEventRegistration filter, CloudEvent event) {
        read(filter.workflow(), filter.task(), event);
    }

    /** What the step reads of the event, as the engine does it. */
    static WorkflowModel read(WorkflowContext workflow, TaskContext step, CloudEvent event) {
        WorkflowModelFactory models = workflow.definition().application().modelFactory();
        return ((ListenTask) step.task()).getListen().getRead() == ListenAndReadAs.ENVELOPE ? models.from(event)
                : models.from(event.getData());
    }

    private static WorkflowModelFactory models(TypeEventRegistration filter) {
        return filter.workflow().definition().application().modelFactory();
    }
}
