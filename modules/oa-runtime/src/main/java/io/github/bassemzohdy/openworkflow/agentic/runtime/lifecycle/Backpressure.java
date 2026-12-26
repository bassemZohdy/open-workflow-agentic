package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

/** Whether this process has so much work waiting that it must not take on more. What it has accepted always goes on. */
@FunctionalInterface
public interface Backpressure {
    boolean refusesNewWork();
}
