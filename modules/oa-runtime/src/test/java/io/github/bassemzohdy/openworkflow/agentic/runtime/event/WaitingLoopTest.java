package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** When the platform serves the steps that wait for it. */
class WaitingLoopTest {

    private static final Duration LONG = Duration.ofMinutes(1);

    private final WaitingSteps steps = new WaitingSteps("anything", 1, limit -> Duration.ZERO);
    private final Semaphore passes = new Semaphore(0);
    private WaitingLoop loop;

    private void start(Duration interval, Supplier<Optional<Duration>> pass) {
        loop = new WaitingLoop("waiting-loop-test", "serve the test", interval, () -> {
            passes.release();
            return pass.get();
        });
        loop.start(steps);
    }

    private boolean passes(int number) throws InterruptedException {
        return passes.tryAcquire(number, 10, TimeUnit.SECONDS);
    }

    private boolean anotherPass() throws InterruptedException {
        return passes.tryAcquire(300, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void stop() {
        loop.stop();
    }

    @Test
    void passesComeRegularlyAlsoAfterAFailureAndTheLogTellsOnce() throws Exception {
        List<Integer> messages = new CopyOnWriteArrayList<>();
        Logger log = Logger.getLogger(WaitingLoop.class.getName());
        Handler listener = new Handler() {
            @Override
            public void publish(LogRecord message) {
                if (message.getLevel().intValue() >= Level.INFO.intValue()) {
                    messages.add(message.getLevel().intValue());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        log.addHandler(listener);
        try {
            AtomicInteger pass = new AtomicInteger();
            start(Duration.ofMillis(20), () -> {
                if (pass.incrementAndGet() < 4) {
                    throw new IllegalStateException("no database");
                }
                return Optional.empty();
            });
            assertTrue(passes(8));
        } finally {
            log.removeHandler(listener);
        }
        assertEquals(List.of(Level.WARNING.intValue(), Level.INFO.intValue()), messages, "that it began, and that it is over");
    }

    @Test
    void aPassComesAtOnceIfSomebodyAsksOrIfThePassItselfDoes() throws Exception {
        AtomicInteger pass = new AtomicInteger();
        start(LONG, () -> Optional.of(pass.incrementAndGet() == 2 ? Duration.ofMillis(10) : LONG));
        assertTrue(passes(1));
        assertFalse(anotherPass());
        loop.look();
        assertTrue(passes(2), "the one that was asked for, and the one that this one needed");
        assertFalse(anotherPass());
    }

    /** What happened during a pass can have been too late for it. */
    @Test
    void aRequestDuringAPassLeadsToOneMore() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        start(LONG, () -> {
            try {
                assertTrue(requested.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
            return Optional.empty();
        });
        assertTrue(passes(1));
        loop.look();
        loop.look();
        requested.countDown();
        assertTrue(passes(1));
        assertFalse(anotherPass(), "one is enough for both requests");
    }

    @Test
    void theEndDoesNotWaitForTheNextPass() throws Exception {
        start(LONG, () -> Optional.of(Duration.ofSeconds(2)));
        assertTrue(passes(1));
        assertFalse(anotherPass(), "it is planned by now");
        long begin = System.nanoTime();
        assertTrue(loop.stop());
        assertTrue(System.nanoTime() - begin < TimeUnit.SECONDS.toNanos(1));
        loop.look();
        assertFalse(anotherPass());
    }

    @Test
    void theEndLetsThePresentPassFinish() throws Exception {
        AtomicInteger finished = new AtomicInteger();
        start(LONG, () -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException interrupted) {
                throw new IllegalStateException(interrupted);
            }
            finished.incrementAndGet();
            return Optional.of(Duration.ZERO);
        });
        assertTrue(passes(1));
        assertTrue(loop.stop());
        assertEquals(1, finished.get());
        assertFalse(anotherPass());
    }
}
