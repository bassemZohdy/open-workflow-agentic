package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.lifecycle.TaskCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskFailedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowStatusEvent;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the engine from working in the timer thread of the JVM (docs/lifecycle.md, section 9.16).
 *
 * <p>{@link CompletableFuture} has a single thread for all time limits and delays of the process. When a time limit is over,
 * and after the delay before another attempt, the engine goes on in that thread: with the next step, and with all that the
 * listeners read and write in the database. As long as that takes, no other time limit ends and no other attempt begins,
 * whatever the workflow. The engine goes on in the thread in which its listeners answer, so this one answers in a thread of
 * the application. It hears of whatever the engine does first after a time limit or a delay.
 *
 * <p>The thread also passes its class loader on to the threads that go on with the work. It has the one of the thread that
 * needed it first, which can be a wrong one. A library that looks for its parts there for the first time does not find them,
 * and then does not work until the end of the process. So the thread gets the class loader of the application.
 */
@ApplicationScoped
@Unremovable
public class TimerThreadGuard implements WorkflowExecutionCompletableListener, WorkflowApplicationBuilderCustomizer {

    /** The name that the JDK gives to this thread. */
    private static final String TIMER = "CompletableFutureDelayScheduler";

    /** Before the engine exists, so that no workflow is earlier. */
    @Override
    public void customize(WorkflowApplication.Builder builder) {
        CompletableFuture.runAsync(() -> Thread.currentThread().setContextClassLoader(TimerThreadGuard.class.getClassLoader()),
                CompletableFuture.delayedExecutor(0, TimeUnit.NANOSECONDS, Runnable::run)).join();
    }

    /** Before the listeners that take their time. */
    @Override
    public int priority() {
        return 0;
    }

    @Override
    public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
        return leaveTimer(event.workflowContext());
    }

    @Override
    public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
        return leaveTimer(event.workflowContext());
    }

    @Override
    public CompletableFuture<?> onTaskCompleted(TaskCompletedEvent event) {
        return leaveTimer(event.workflowContext());
    }

    @Override
    public CompletableFuture<?> onTaskFailed(TaskFailedEvent event) {
        return leaveTimer(event.workflowContext());
    }

    @Override
    public CompletableFuture<?> onWorkflowStatusChanged(WorkflowStatusEvent event) {
        return leaveTimer(event.workflowContext());
    }

    /**
     * The delay of zero lets the timer thread itself pass the answer on, after it has come back from the engine. An answer
     * that is there earlier would let the engine go on in this thread after all.
     */
    private static CompletableFuture<?> leaveTimer(WorkflowContextData workflow) {
        if (!TIMER.equals(Thread.currentThread().getName())) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(() -> { }, CompletableFuture.delayedExecutor(0, TimeUnit.NANOSECONDS,
                workflow.definition().application().executorService()));
    }
}
