package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.lifecycle.TaskCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskFailedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowFailedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowStatusEvent;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The guard with the real engine. However long a listener works, time limits must go on ending. */
@Timeout(60)
class TimerThreadGuardTest {

    /** What this listener heard, and whether a time limit ended while it was at work. */
    private static final class Busy implements WorkflowExecutionCompletableListener {

        private final List<String> heard = new CopyOnWriteArrayList<>();
        private final List<String> blocking = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
            String step = event.taskContext().taskName();
            return step.equals("held") ? new CompletableFuture<>() : work(step + " started");
        }

        @Override
        public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
            return work(event.taskContext().taskName() + " started again");
        }

        @Override
        public CompletableFuture<?> onTaskCompleted(TaskCompletedEvent event) {
            return work(event.taskContext().taskName() + " completed");
        }

        @Override
        public CompletableFuture<?> onTaskFailed(TaskFailedEvent event) {
            return work(event.taskContext().taskName() + " failed");
        }

        @Override
        public CompletableFuture<?> onWorkflowStatusChanged(WorkflowStatusEvent event) {
            return work("workflow " + event.status());
        }

        @Override
        public CompletableFuture<?> onWorkflowFailed(WorkflowFailedEvent event) {
            return work("workflow failed");
        }

        @Override
        public CompletableFuture<?> onWorkflowCompleted(WorkflowCompletedEvent event) {
            return work("workflow completed");
        }

        private CompletableFuture<?> work(String event) {
            heard.add(event);
            try {
                new CompletableFuture<>().orTimeout(1, TimeUnit.MILLISECONDS).get(2, TimeUnit.SECONDS);
            } catch (ExecutionException aTimeLimitHasEnded) {
                return CompletableFuture.completedFuture(null);
            } catch (TimeoutException | InterruptedException noTimeLimitEnds) {
                blocking.add(event);
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Each line ends with what the engine does first after the time limit or the delay. A workflow that waited changes its
     * status first, so another step runs out of time there.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "slow: { wait: { seconds: 30 }, timeout: short } | workflow FAULTED",
            "group: { do: [ slow: { wait: { seconds: 30 }, timeout: short } ] } | group failed",
            "tried: { try: [ held: { set: { n: 0 }, timeout: short } ], catch: { do: [ instead: { set: { n: 1 } } ] } } | instead started",
            "tried: { try: [ slow: { wait: { seconds: 30 }, timeout: short } ], catch: { } } | tried completed",
            "tried: { try: [ slow: { wait: { seconds: 30 } } ], catch: { retry: { limit: { duration: { milliseconds: 50 } } } } } "
                    + "| tried failed",
            "tried: { try: [ fails: { raise: { error: { type: 'https://example.com/errors/broken', status: 500 } } } ], "
                    + "catch: { retry: { delay: { milliseconds: 50 }, limit: { attempt: { count: 1 } } } } } | fails started again"})
    void timeLimitsEndWhileTheWorkflowGoesOnAfterATimeLimitOrADelay(String step, String next) throws Exception {
        Busy busy = new Busy();
        try (WorkflowApplication application = WorkflowApplication.builder().disableLifeCycleCEPublishing()
                .disableStatusChangePublishing().withListener(busy).withListener(new TimerThreadGuard()).build()) {
            var end = application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                    document: { dsl: '1.0.0', namespace: test, name: timer, version: '1.0.0' }
                    use: { timeouts: { short: { after: { milliseconds: 50 } } } }
                    do: [ %s ]
                    """.formatted(step), WorkflowFormat.YAML)).instance(Map.of()).start();
            end.handle((output, failure) -> null).get(30, TimeUnit.SECONDS);
        }
        assertTrue(busy.heard.contains(next), next + " is not among " + busy.heard);
        assertEquals(List.of(), busy.blocking, "no time limit ended meanwhile; heard: " + busy.heard);
    }

    @Test
    void workThatComesFromTheTimerFindsTheClassesOfTheApplication() throws Exception {
        try (var ofAnother = new URLClassLoader(new URL[0], null)) {
            inTimer(() -> {
                Thread.currentThread().setContextClassLoader(ofAnother);
                return null;
            });
            new TimerThreadGuard().customize(WorkflowApplication.builder());
            assertSame(TimerThreadGuard.class.getClassLoader(), inTimer(() -> Thread.currentThread().getContextClassLoader()));
        }
    }

    private static <T> T inTimer(Callable<T> work) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(0, TimeUnit.NANOSECONDS, Runnable::run).execute(() -> {
            try {
                assertEquals("CompletableFutureDelayScheduler", Thread.currentThread().getName());
                result.complete(work.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result.get(10, TimeUnit.SECONDS);
    }
}
