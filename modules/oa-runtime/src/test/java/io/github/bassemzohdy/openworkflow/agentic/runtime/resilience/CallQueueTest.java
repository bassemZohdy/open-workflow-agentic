package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CallQueueTest {

    private final Set<String> obsolete = new HashSet<>();
    private boolean open = true;
    private long now = Long.MAX_VALUE - 5; // The clock of the machine can go over its end.

    /** A call like "a1" goes to the service "a". */
    private final class Call implements CallQueue.Call {
        private final String name;

        Call(String name) {
            this.name = name;
        }

        @Override
        public String service() {
            return name.substring(0, 1);
        }

        @Override
        public boolean isObsolete() {
            return obsolete.contains(name);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private CallQueue<Call> queue(int perService, int total) {
        return new CallQueue<>(perService, total, () -> now, () -> open);
    }

    private void add(CallQueue<Call> queue, boolean now, String... calls) {
        for (String call : calls) {
            assertEquals(now, queue.add(new Call(call)), call);
        }
    }

    private static List<String> done(CallQueue<Call> queue, String service) {
        return queue.done(service).stream().map(Call::toString).toList();
    }

    @Test
    void oneServiceCannotTakeThePlacesOfTheOthers() {
        var queue = queue(2, 4);
        add(queue, true, "a1", "a2");
        add(queue, false, "a3", "a4");
        add(queue, true, "b1", "c1");
        add(queue, false, "d1"); // All places are taken.
        assertEquals("a", queue.busiest());
        assertEquals(List.of("d1"), done(queue, "b"), "the service a has its two calls");
        assertEquals(List.of("a3"), done(queue, "a"));
        assertEquals(List.of("a4"), done(queue, "a"));
        assertEquals(0, queue.waiting());
        assertEquals(4, queue.running());
    }

    @Test
    void allCallsWaitWhileNoneMayBeMade() {
        var queue = queue(2, 2);
        add(queue, true, "a1");
        open = false;
        add(queue, false, "a2", "b1");
        assertEquals(List.of(), done(queue, "a"));
        assertEquals(List.of(), queue.next());
        assertEquals(2, queue.waiting());
        open = true;
        assertEquals(List.of("a2", "b1"), queue.next().stream().map(Call::toString).toList());
    }

    @Test
    void theServicesTakeTurns() {
        var queue = queue(1, 1);
        add(queue, true, "a1");
        add(queue, false, "a2", "a3", "b1", "b2", "c1");
        assertEquals(List.of("a2"), done(queue, "a"));
        assertEquals(List.of("b1"), done(queue, "a"));
        assertEquals(List.of("c1"), done(queue, "b"));
        assertEquals(List.of("a3"), done(queue, "c"));
        assertEquals(List.of("b2"), done(queue, "a"));
        assertEquals(List.of(), done(queue, "b"));
        assertEquals(0, queue.running());
        assertEquals("none", queue.busiest(), "nothing is kept of a service without calls");
    }

    @Test
    void obsoleteCallsAreNotMadeAndLeaveTheQueue() {
        var queue = queue(1, 2);
        add(queue, true, "a1");
        add(queue, false, "a2", "a3", "a4", "a5");
        obsolete.addAll(List.of("a2", "a4"));
        assertEquals(List.of("a3"), done(queue, "a"));
        assertEquals(2, queue.waiting());
        queue.removeObsolete();
        assertEquals(1, queue.waiting());
        obsolete.add("a5");
        assertEquals(List.of(), done(queue, "a"));
        assertEquals(0, queue.waiting());
        add(queue, true, "a6");
    }

    @Test
    void whateverHappensNoPlaceIsLostAndNoCallForgotten() {
        var random = new Random(110);
        for (int round = 0; round < 200; round++) {
            var queue = queue(1 + random.nextInt(3), 3 + random.nextInt(3));
            var running = new ArrayDeque<String>();
            var made = new HashMap<String, Integer>();
            for (int i = 0; i < 300; i++) {
                if (i < 200 && random.nextBoolean()) {
                    String name = "abcdefgh".charAt(random.nextInt(8)) + "" + i;
                    made.put(name, 0);
                    if (queue.add(new Call(name))) {
                        running.add(name);
                        made.merge(name, 1, Integer::sum);
                    }
                } else if (!running.isEmpty()) {
                    String ended = running.remove().substring(0, 1);
                    switch (random.nextInt(4)) {
                        case 0 -> queue.failed(ended, Duration.ofSeconds(random.nextInt(3)));
                        case 1 -> queue.unanswered(ended, now - random.nextInt(2));
                        default -> queue.answered(ended);
                    }
                    now += random.nextInt(1_000_000_000);
                    for (String next : done(queue, ended)) {
                        running.add(next);
                        made.merge(next, 1, Integer::sum);
                    }
                }
                assertEquals(running.size(), queue.running());
            }
            while (!running.isEmpty() || queue.waiting() > 0) {
                now += CallQueue.LONGEST_PAUSE.toNanos();
                if (running.isEmpty()) {
                    queue.next().forEach(call -> {
                        running.add(call.toString());
                        made.merge(call.toString(), 1, Integer::sum);
                    });
                    assertFalse(running.isEmpty(), "somebody is next");
                }
                for (String next : done(queue, running.remove().substring(0, 1))) {
                    running.add(next);
                    made.merge(next, 1, Integer::sum);
                }
            }
            assertEquals(0, queue.waiting());
            assertEquals(Set.of(1), new HashSet<>(made.values()));
        }
    }

    private void fail(CallQueue<Call> queue, int times) {
        for (int i = 0; i < times; i++) {
            queue.failed("a", Duration.ZERO);
        }
    }

    @Test
    void aServiceThatFailsAgainAndAgainGetsOneCallAtATimeUntilItWorks() {
        var queue = queue(4, 20);
        add(queue, true, "a1", "a2", "a3", "a4");
        add(queue, false, "a5", "a6", "a7", "a8", "a9", "a10");
        fail(queue, 4);
        assertEquals(0, queue.slowed());
        assertTrue(queue.failed("a", Duration.ZERO), "now it is slowed down");
        assertFalse(queue.failed("a", Duration.ZERO), "nothing new");
        assertEquals(1, queue.slowed());
        add(queue, true, "b1", "b2", "b3");
        assertEquals(List.of(), done(queue, "a"));
        assertEquals(List.of(), done(queue, "a"));
        assertEquals(List.of(), done(queue, "a"));
        assertEquals(List.of("a5"), done(queue, "a"), "one that tries it");
        queue.failed("a", Duration.ZERO);
        assertEquals(List.of("a6"), done(queue, "a"));
        queue.answered("a");
        assertEquals(List.of("a7", "a8"), done(queue, "a"));
        queue.answered("a");
        assertEquals(List.of("a9", "a10"), done(queue, "a"));
        assertEquals(0, queue.slowed());
    }

    @Test
    void failuresBetweenGoodAnswersDoNotCount() {
        var queue = queue(2, 4);
        add(queue, true, "a1", "a2");
        for (int i = 0; i < 10; i++) {
            fail(queue, CallQueue.FAILURES - 1);
            assertEquals(0, queue.slowed());
            queue.answered("a");
        }
    }

    @Test
    void aFailureAfterTheFirstGoodAnswersSlowsItDownAgain() {
        var queue = queue(4, 4);
        add(queue, true, "a1");
        fail(queue, CallQueue.FAILURES);
        queue.answered("a"); // Two at a time.
        fail(queue, 1);
        assertEquals(List.of(), done(queue, "a"));
        add(queue, true, "a2");
        add(queue, false, "a3");
    }

    @Test
    void aServiceIsLeftAloneForAsLongAsItSays() {
        var queue = queue(3, 4);
        add(queue, true, "a1");
        assertTrue(queue.failed("a", Duration.ofSeconds(10)));
        queue.failed("a", Duration.ofSeconds(2)); // An earlier end does not count.
        assertEquals(Duration.ofSeconds(10), queue.pause("a"));
        add(queue, false, "a2", "a3");
        assertEquals(List.of(), done(queue, "a"));
        now += Duration.ofSeconds(10).toNanos() - 1;
        assertEquals(List.of(), queue.next());
        now++;
        add(queue, false, "a4"); // The others came first.
        assertEquals("[a2]", queue.next().toString());
        assertEquals(Duration.ZERO, queue.pause("a"));
        assertEquals(Duration.ZERO, queue.pause("b"));
    }

    @Test
    void aPauseThatBeginsWhileOthersHoldTheLastPlaceEnds() {
        var queue = queue(2, 2);
        add(queue, true, "b1", "c1");
        add(queue, false, "a1");
        queue.failed("a", Duration.ofSeconds(1)); // An approved call, which this queue does not know.
        assertEquals(List.of(), done(queue, "b"));
        assertEquals(List.of(), done(queue, "c"));
        now += Duration.ofSeconds(1).toNanos();
        assertEquals("[a1]", queue.next().toString());
        assertEquals(0, queue.waiting());
    }

    @Test
    void aPauseHasALimit() {
        var queue = queue(1, 1);
        queue.failed("a", Duration.ofDays(400));
        assertEquals(CallQueue.LONGEST_PAUSE, queue.pause("a"));
    }

    @Test
    void aCallWithoutAnswerCountsOnlyIfNoOtherOneGotAnAnswer() {
        var queue = queue(9, 9);
        add(queue, true, "a1", "a2", "a3", "a4", "a5", "a6");
        long begin = ++now;
        now++;
        queue.answered("a");
        now++;
        for (int i = 0; i < 6; i++) {
            assertFalse(queue.unanswered("a", begin));
        }
        for (int i = 0; i < 4; i++) {
            assertFalse(queue.unanswered("a", now));
        }
        assertTrue(queue.unanswered("a", now));
    }

    @Test
    void aFailingServiceIsRememberedForAWhile() {
        var queue = queue(2, 4);
        fail(queue, CallQueue.FAILURES);
        add(queue, true, "b1");
        done(queue, "b");
        assertEquals(1, queue.slowed());
        add(queue, true, "a1");
        add(queue, false, "a2");
        assertEquals(List.of("a2"), done(queue, "a"));
        done(queue, "a");
        now += CallQueue.MEMORY.toNanos() + 1;
        add(queue, true, "b2");
        done(queue, "b");
        assertEquals(0, queue.slowed());
        add(queue, true, "a3", "a4");
    }

    @Test
    void settingsThatCannotWorkAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> queue(0, 1));
        assertThrows(IllegalArgumentException.class, () -> queue(3, 2));
        ServiceCalls.requireThreads(150, 200);
        assertThrows(IllegalArgumentException.class, () -> ServiceCalls.requireThreads(151, 200));
    }
}
