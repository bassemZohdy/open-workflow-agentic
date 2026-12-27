package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.HeldConnections;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** An approved call holds a connection while its service works, and an undo holds two (ADRs 0036 and 0040). */
@ApplicationScoped
public class EffectCallConnections implements HeldConnections {
    private final int most;

    @Inject
    public EffectCallConnections(EffectCallSettings settings) {
        most = new ApprovedCalls(settings).maxConnections();
    }

    /** For the container's proxy. */
    protected EffectCallConnections() {
        most = 0;
    }

    @Override
    public int most() {
        return most;
    }
}
