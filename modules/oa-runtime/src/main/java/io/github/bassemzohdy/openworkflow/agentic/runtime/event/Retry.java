package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import java.time.Duration;

/** When something is tried again that did not work. The pauses grow with each failure. For one thread only. */
public final class Retry {

    public static final Duration FIRST = Duration.ofMillis(100);
    public static final Duration LAST = Duration.ofSeconds(30);

    private int failures;
    private long at;

    /** It did not work. The next attempt comes after a pause that suits the number of failures, or {@code atLeast}. */
    public void postpone(Duration atLeast) {
        failures++;
        Duration pause = FIRST.multipliedBy(1L << Math.min(failures, 10));
        pause = pause.compareTo(LAST) < 0 ? pause : LAST;
        at = System.nanoTime() + (pause.compareTo(atLeast) < 0 ? atLeast : pause).toNanos();
    }

    /** It worked. */
    public void reset() {
        failures = 0;
    }

    public int failures() {
        return failures;
    }

    public boolean isDue() {
        return failures == 0 || System.nanoTime() - at >= 0;
    }

    /** How long the pause still is; negative when it is over. */
    public Duration left() {
        return Duration.ofNanos(at - System.nanoTime());
    }

    /** Whether to log the last failure: the first, second, fourth, eighth ... in a row. */
    public boolean isToBeLogged() {
        return Integer.bitCount(failures) == 1;
    }
}
