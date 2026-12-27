package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate.Operation;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class OrderlyStopTest {

    private final PersistenceCommitGate checkpoints = new PersistenceCommitGate(Duration.ofSeconds(10));
    private final AtomicInteger calls = new AtomicInteger();

    @AfterEach
    void close() {
        checkpoints.close();
    }

    private OrderlyStop stop(Duration patience) {
        return new OrderlyStop(checkpoints, calls::get, patience);
    }

    @Test
    void anAnswerThatComesInTimeIsRecorded() throws Exception {
        calls.set(1);
        OrderlyStop stop = stop(Duration.ofSeconds(10));
        var stopping = CompletableFuture.runAsync(stop::stop);
        while (!stop.isStopping()) {
            Thread.onSpinWait();
        }
        assertFalse(stop.isOver());
        var written = new CompletableFuture<Void>();
        var step = checkpoints.commit(Operation.TASK_COMPLETED, () -> written, () -> { });
        calls.set(0);
        TimeUnit.MILLISECONDS.sleep(500);
        assertFalse(stopping.isDone(), "the checkpoint is not done yet");
        written.complete(null);
        step.get(1, TimeUnit.SECONDS);
        stopping.get(5, TimeUnit.SECONDS);
        assertTrue(stop.isOver());
    }

    @Test
    void nothingIsRecordedAfterTheEnd() {
        calls.set(1);
        long begin = System.nanoTime();
        stop(Duration.ofMillis(300)).stop();
        long took = (System.nanoTime() - begin) / 1_000_000;
        assertTrue(took >= 300 && took < 5_000, took + " ms");
        var writes = new AtomicInteger();
        var failure = checkpoints.commit(Operation.FAILED, () -> {
            writes.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, () -> { });
        assertFalse(failure.isDone(), "the workflow stays where it is");
        assertEquals(0, writes.get());
        assertTrue(checkpoints.status().failure().isEmpty(), "that is no lost checkpoint");
    }

    @Test
    void withoutWorkItEndsAtOnce() {
        long begin = System.nanoTime();
        stop(Duration.ofSeconds(10)).stop();
        assertTrue(System.nanoTime() - begin < TimeUnit.SECONDS.toNanos(3));
    }

    @Test
    void thePatienceHasLimits() {
        assertThrows(IllegalArgumentException.class, () -> stop(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> stop(Duration.ofMinutes(6)));
    }
}
