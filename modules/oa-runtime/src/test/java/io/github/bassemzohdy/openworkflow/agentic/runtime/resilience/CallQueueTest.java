package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CallQueueTest {

    private final Set<String> obsolete = new HashSet<>();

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
        var queue = new CallQueue<Call>(2, 4);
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
    void theServicesTakeTurns() {
        var queue = new CallQueue<Call>(1, 1);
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
        var queue = new CallQueue<Call>(1, 2);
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
            var queue = new CallQueue<Call>(1 + random.nextInt(3), 3 + random.nextInt(3));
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
                    for (String next : done(queue, running.remove().substring(0, 1))) {
                        running.add(next);
                        made.merge(next, 1, Integer::sum);
                    }
                }
                assertEquals(running.size(), queue.running());
            }
            while (!running.isEmpty()) {
                for (String next : done(queue, running.remove().substring(0, 1))) {
                    running.add(next);
                    made.merge(next, 1, Integer::sum);
                }
            }
            assertEquals(0, queue.waiting());
            assertEquals(Set.of(1), new HashSet<>(made.values()));
        }
    }

    @Test
    void settingsThatCannotWorkAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new CallQueue<Call>(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new CallQueue<Call>(3, 2));
        ServiceCalls.requireThreads(150, 200);
        assertThrows(IllegalArgumentException.class, () -> ServiceCalls.requireThreads(151, 200));
    }
}
